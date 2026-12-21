package me.cortex.voxy.client.core.vk.render;

import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import me.cortex.voxy.client.core.RenderProperties;
import me.cortex.voxy.client.core.vk.VulkanDevicePatcher;
import me.cortex.voxy.client.iris.IrisShaderPatch;
import org.lwjgl.system.MemoryStack;
import me.cortex.voxy.client.core.vk.VkFrameCtx;
import me.cortex.voxy.client.core.vk.VkImage2D;
import me.cortex.voxy.client.core.vk.VkShaderPipeline;
import me.cortex.voxy.client.core.vk.VkShaderSource;
import me.cortex.voxy.client.iris.VulkanVoxyFrame;
import me.cortex.voxy.common.Logger;
import org.joml.Matrix4f;
import org.joml.Vector4f;

import java.lang.ref.WeakReference;
import java.util.Arrays;
import java.util.List;

import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.opengl.GL33C.*;

/** Supplies the pack's terrain buffers before Iris starts deferred shading. */
public final class VkIrisTerrain {
    // These views belong to Iris and are valid only for this call.
    public record Targets(GpuTextureView[] solid, GpuTextureView[] blended, Object patch) {
        boolean writeVanillaDepth(int screenWidth, int screenHeight, VkViewport viewport) {
            var data = (IrisShaderPatch) patch;
            return data.emitToVanillaDepth() && (data.useViewportDims()
                    || (viewport.width == screenWidth && viewport.height == screenHeight));
        }

        long[] views(boolean translucent) {
            return Arrays.stream(translucent ? blended : solid).mapToLong(VkFrameHost::vkView).toArray();
        }
    }

    // Keep the borrowed views and the export image on the render call stack.
    // A skipped frame or an exception must not leave any Iris target on a renderer.
    record DrawTargets(Targets targets, long opaqueDepth) {}

    DrawTargets drawTargets(Targets targets) {
        return targets == null ? null : new DrawTargets(targets, opaque.view);
    }

    private final VkFrameCtx ctx;
    private VkImage2D opaque, translucent;
    private VkShaderPipeline depth;
    private long sampler;
    private boolean keepMaskedDepth;
    private WeakReference<Object> failed = new WeakReference<>(null);
    private VkTerrainPipelines.Formats failedFormats;
    private int failedWidth, failedHeight;
    private WeakReference<Object> latePipeline = new WeakReference<>(null);
    private String output = "pending";

    // Match the last completed frame to the current Iris pipeline. A replacement pipeline
    // must never inherit the previous pack's fallback or retain any borrowed target.
    void recorded(Object pipeline, boolean packTargets) {
        Object late = packTargets ? null : pipeline;
        if (latePipeline.get() != late) latePipeline = new WeakReference<>(late);
        output = packTargets ? "Iris targets" : late != null ? "late composite (fallback)" : "Voxy compositor";
    }

    boolean usesPackTargets(Object pipeline) {
        return pipeline != null && latePipeline.get() != pipeline;
    }

    String output() {
        return output;
    }

    private WeakReference<Object> logged = new WeakReference<>(null);
    private WeakReference<Object> mismatched = new WeakReference<>(null);
    // Pipeline compilation is synchronous on Minecraft's render thread. Never retain a borrowed view.
    private static Targets compiling;

    VkIrisTerrain(VkFrameCtx ctx, RenderProperties properties) {
        this.ctx = ctx;
    }

    boolean prepare(Targets targets, int width, int height, VkViewport viewport, VkTerrainRenderer terrain) {
        if (width < 1 || height < 1 || targets.patch() == null) return false;
        VkTerrainPipelines.Formats formats = null;
        try {
            var patch = (IrisShaderPatch) targets.patch();
            keepMaskedDepth = patch.skipShaderDepthHackFix();
            float[] scale = patch.getRenderScale();
            width = scaledExtent(width, scale[0]);
            height = scaledExtent(height, scale[1]);
            if (targets.solid().length == 0) return false;
            for (var set : List.of(targets.solid(), targets.blended())) {
                if (set.length > VulkanDevicePatcher.maxColorAttachments) {
                    throw new IllegalArgumentException("Too many color targets for this Vulkan device");
                }
                for (var view : set) {
                    if (!matches(view, width, height)) {
                        if (mismatched.get() != patch) {
                            mismatched = new WeakReference<>(patch);
                            Logger.warn("Missing or undersized Iris attachment for Vulkan viewport "
                                    + width + "x" + height + ". Using the late composite until targets are ready.");
                        }
                        return false;
                    }
                }
            }
            formats = new VkTerrainPipelines.Formats(
                    Arrays.stream(targets.solid()).map(VkFrameHost::vkFormat).toList(),
                    Arrays.stream(targets.blended()).map(VkFrameHost::vkFormat).toList());
            if (failed.get() == patch && failedWidth == width && failedHeight == height
                    && formats.equals(failedFormats)) return false;
            viewport.setScreenSize(width, height);
            viewport.ensureTargets();
            if (depth == null) {
                sampler = VkImage2D.createSampler(ctx.vk(), false, false);
                depth = new VkShaderPipeline(ctx, "iris-depth",
                        VkShaderSource.load("voxy:post/iris_depth.comp", VkShaderSource.defs().build()),
                        Integer.BYTES, List.of(VkShaderPipeline.sampler(0), VkShaderPipeline.image(1)));
            }
            if (opaque == null || opaque.width != width || opaque.height != height || translucent == null) {
                var nextOpaque = depthImage(width, height);
                VkImage2D nextTranslucent;
                try {
                    nextTranslucent = depthImage(width, height);
                } catch (RuntimeException | Error failure) {
                    nextOpaque.free();
                    throw failure;
                }
                releaseImages();
                opaque = nextOpaque;
                translucent = nextTranslucent;
            }
            compiling = targets;
            if (!terrain.prepareIris(viewport, formats)) {
                throw new IllegalStateException("Missing a compatible terrain or translucent shader");
            }
            failed.clear();
            failedFormats = null;
            return true;
        } catch (RuntimeException | LinkageError failure) {
            if (failed.get() == targets.patch() && failedWidth == width && failedHeight == height
                    && java.util.Objects.equals(formats, failedFormats)) return false;
            failed = new WeakReference<>(targets.patch());
            failedWidth = width;
            failedHeight = height;
            failedFormats = formats;
            Logger.warn("Voxy could not prepare Iris terrain. Using the late composite.", failure);
            return false;
        } finally {
            compiling = null;
        }
    }

    static void configure(VkShaderPipeline.GfxDesc desc, boolean water, IrisShaderPatch patch) {
        if (compiling == null || compiling.patch() != patch) throw new IllegalStateException("Missing active Iris targets");
        var views = water ? compiling.blended() : compiling.solid();
        desc.packFormats = Arrays.stream(views).mapToInt(VkFrameHost::vkFormat).toArray();
        desc.packBlends = new VkShaderPipeline.Blend[views.length];
        if (!water || !desc.colorWrite) return;
        for (int i = 0; i < views.length; i++) {
            var state = patch.getBlendState(i);
            if (state == null && desc.blend) {
                desc.packBlends[i] = new VkShaderPipeline.Blend(VK_BLEND_FACTOR_SRC_ALPHA,
                        VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA, VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA);
            } else if (state != null && !state.off()) {
                desc.packBlends[i] = new VkShaderPipeline.Blend(colorFactor(state.sRGB()), colorFactor(state.dRGB()),
                        factor(state.sA()), factor(state.dA()));
            }
        }
        validateBlends(desc.packBlends, VulkanDevicePatcher.independentBlend,
                VulkanDevicePatcher.maxDualSourceAttachments);
    }

    static void validateBlends(VkShaderPipeline.Blend[] blends, boolean independent, int maxDualSources) {
        for (var blend : blends) {
            if (!independent && !java.util.Objects.equals(blend, blends[0])) {
                throw new IllegalStateException("This pack needs independent attachment blending");
            }
            if (blend != null && blends.length > maxDualSources && (dual(blend.srcRgb()) || dual(blend.dstRgb())
                    || dual(blend.srcAlpha()) || dual(blend.dstAlpha()))) {
                throw new IllegalStateException("This pack requests dual-source blending with " + blends.length
                        + " attachments, device limit " + maxDualSources);
            }
        }
    }

    private static boolean dual(int factor) {
        return factor == VK_BLEND_FACTOR_SRC1_COLOR || factor == VK_BLEND_FACTOR_ONE_MINUS_SRC1_COLOR
                || factor == VK_BLEND_FACTOR_SRC1_ALPHA || factor == VK_BLEND_FACTOR_ONE_MINUS_SRC1_ALPHA;
    }

    private static int colorFactor(int value) {
        // The patch has no blend-color setter. All four constants are zero, so using
        // CONSTANT_COLOR for RGB also works on portability devices without constantAlphaColorBlendFactors.
        return switch (value) {
            case GL_CONSTANT_ALPHA -> VK_BLEND_FACTOR_CONSTANT_COLOR;
            case GL_ONE_MINUS_CONSTANT_ALPHA -> VK_BLEND_FACTOR_ONE_MINUS_CONSTANT_COLOR;
            default -> factor(value);
        };
    }

    static int factor(int value) {
        return switch (value) {
            case GL_ZERO -> VK_BLEND_FACTOR_ZERO;
            case GL_ONE -> VK_BLEND_FACTOR_ONE;
            case GL_SRC_COLOR -> VK_BLEND_FACTOR_SRC_COLOR;
            case GL_ONE_MINUS_SRC_COLOR -> VK_BLEND_FACTOR_ONE_MINUS_SRC_COLOR;
            case GL_SRC_ALPHA -> VK_BLEND_FACTOR_SRC_ALPHA;
            case GL_ONE_MINUS_SRC_ALPHA -> VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA;
            case GL_DST_ALPHA -> VK_BLEND_FACTOR_DST_ALPHA;
            case GL_ONE_MINUS_DST_ALPHA -> VK_BLEND_FACTOR_ONE_MINUS_DST_ALPHA;
            case GL_DST_COLOR -> VK_BLEND_FACTOR_DST_COLOR;
            case GL_ONE_MINUS_DST_COLOR -> VK_BLEND_FACTOR_ONE_MINUS_DST_COLOR;
            case GL_SRC_ALPHA_SATURATE -> VK_BLEND_FACTOR_SRC_ALPHA_SATURATE;
            case GL_SRC1_COLOR -> VK_BLEND_FACTOR_SRC1_COLOR;
            case GL_ONE_MINUS_SRC1_COLOR -> VK_BLEND_FACTOR_ONE_MINUS_SRC1_COLOR;
            case GL_SRC1_ALPHA -> VK_BLEND_FACTOR_SRC1_ALPHA;
            case GL_ONE_MINUS_SRC1_ALPHA -> VK_BLEND_FACTOR_ONE_MINUS_SRC1_ALPHA;
            case GL_CONSTANT_COLOR -> VK_BLEND_FACTOR_CONSTANT_COLOR;
            case GL_ONE_MINUS_CONSTANT_COLOR -> VK_BLEND_FACTOR_ONE_MINUS_CONSTANT_COLOR;
            case GL_CONSTANT_ALPHA -> VK_BLEND_FACTOR_CONSTANT_ALPHA;
            case GL_ONE_MINUS_CONSTANT_ALPHA -> VK_BLEND_FACTOR_ONE_MINUS_CONSTANT_ALPHA;
            default -> throw new IllegalArgumentException("Unsupported Vulkan blend factor " + value);
        };
    }

    void captureOpaque(VkViewport viewport) {
        exportDepth(viewport, opaque);
    }

    void publish(VkViewport viewport, Targets targets) {
        exportDepth(viewport, translucent);
        var projection = new Matrix4f(viewport.projection);
        projection.setRow(2, projection.getRow(2, new Vector4f()).mul(-2).add(projection.getRow(3, new Vector4f())));
        VulkanVoxyFrame.setMatrices(projection, viewport.modelView, viewport.nearPlane, viewport.farPlane);
        VulkanVoxyFrame.setDepth(opaque, translucent);

        if (logged.get() != targets.patch()) {
            logged = new WeakReference<>(targets.patch());
            var patch = (IrisShaderPatch)targets.patch();
            Logger.info("Voxy Vulkan terrain supplied Iris colour, material and both depths before deferred shading"
                    + " (opaque " + Arrays.toString(patch.getOpqaueTargets())
                    + ", translucent " + Arrays.toString(patch.getTranslucentTargets()) + ")");
        }
    }

    private static boolean matches(GpuTextureView view, int width, int height) {
        return view instanceof VulkanGpuTextureView vk && !vk.isClosed() && vk.vkImageView() != 0
                && covers(view.getWidth(0), view.getHeight(0), width, height);
    }

    static int scaledExtent(int size, float scale) {
        if (size < 1 || !Float.isFinite(scale) || scale <= 0) {
            throw new IllegalArgumentException("Invalid Iris render extent");
        }
        // VulkanVoxyFrame.beginFrame likewise keeps a one-pixel minimum.
        return Math.max(1, (int) (size * scale));
    }

    static boolean covers(int targetWidth, int targetHeight, int width, int height) {
        // VkRenderPasses limits both the render area and scissor to the scaled viewport.
        return width > 0 && height > 0 && targetWidth >= width && targetHeight >= height;
    }

    private VkImage2D depthImage(int width, int height) {
        return new VkImage2D(ctx, width, height, 1, VK_FORMAT_R32_SFLOAT,
                VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT, VK_IMAGE_ASPECT_COLOR_BIT, false);
    }

    private void exportDepth(VkViewport viewport, VkImage2D output) {
        var cmd = ctx.cmd();
        output.transition(VK_IMAGE_LAYOUT_GENERAL, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_ACCESS_MEMORY_READ_BIT,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT);
        depth.bind(cmd);
        try (var stack = MemoryStack.stackPush(); var bindings = depth.binder()) {
            depth.pushConstants(cmd, stack.malloc(Integer.BYTES).putInt(0, keepMaskedDepth ? 1 : 0));
            bindings.sampler(0, viewport.depthSampleView, sampler, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)
                    .image(1, output.view).push(cmd);
        }
        vkCmdDispatch(cmd, (viewport.width + 7) / 8, (viewport.height + 7) / 8, 1);
        output.transition(VK_IMAGE_LAYOUT_GENERAL, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT,
                VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
    }

    private void releaseImages() {
        if (opaque != null || translucent != null) VulkanVoxyFrame.setDepth(null, null);
        if (opaque != null) opaque.free();
        if (translucent != null) translucent.free();
        opaque = translucent = null;
    }

    void free() {
        releaseImages();
        if (depth != null) depth.free();
    }
}
