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

    private final VkFrameCtx ctx;
    private VkImage2D opaque, translucent;
    private VkShaderPipeline depth;
    private long sampler;
    private boolean keepMaskedDepth;
    private WeakReference<Object> failed = new WeakReference<>(null);
    private WeakReference<Object> logged = new WeakReference<>(null);
    // Pipeline compilation is synchronous on Minecraft's render thread. Never retain a borrowed view.
    private static Targets compiling;

    VkIrisTerrain(VkFrameCtx ctx, RenderProperties properties) {
        this.ctx = ctx;
    }

    boolean prepare(Targets targets, int width, int height, VkViewport viewport, VkTerrainRenderer terrain) {
        if (width < 1 || height < 1 || failed.get() == targets.patch()) return false;
        try {
            var patch = (IrisShaderPatch) targets.patch();
            keepMaskedDepth = patch.skipShaderDepthHackFix();
            float[] scale = patch.getRenderScale();
            width = (int) (width * scale[0]);
            height = (int) (height * scale[1]);
            if (width < 1 || height < 1) return false;
            for (var set : List.of(targets.solid(), targets.blended())) {
                if (set.length > VulkanDevicePatcher.maxColorAttachments) {
                    throw new IllegalArgumentException("Too many color targets for this Vulkan device");
                }
                for (var view : set) {
                    if (!matches(view, width, height)) return false;
                }
            }
            viewport.setScreenSize(width, height);
            viewport.ensureTargets();
            if (depth == null) {
                sampler = VkImage2D.createSampler(ctx.vk(), false, false);
                depth = new VkShaderPipeline(ctx, "iris-depth",
                        VkShaderSource.load("voxy:post/iris_depth.comp", VkShaderSource.defs().build()),
                        Integer.BYTES, List.of(VkShaderPipeline.sampler(0), VkShaderPipeline.image(1)));
            }
            if (opaque == null || opaque.width != width || opaque.height != height || translucent == null) {
                releaseImages();
                opaque = depthImage(width, height);
                translucent = depthImage(width, height);
            }
            compiling = targets;
            if (!terrain.prepareIris(viewport, targets, opaque.view)) {
                throw new IllegalStateException("Missing a compatible terrain or translucent shader");
            }
            return true;
        } catch (RuntimeException | LinkageError failure) {
            failed = new WeakReference<>(targets.patch());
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
                desc.packBlends[i] = new VkShaderPipeline.Blend(factor(state.sRGB()), factor(state.dRGB()),
                        factor(state.sA()), factor(state.dA()));
            }
            if (!VulkanDevicePatcher.independentBlend && !java.util.Objects.equals(desc.packBlends[i], desc.packBlends[0])) {
                throw new IllegalStateException("This pack needs independent attachment blending");
            }
        }
    }

    private static int factor(int value) {
        return switch (value) {
            case 0 -> VK_BLEND_FACTOR_ZERO;
            case 1 -> VK_BLEND_FACTOR_ONE;
            case 0x0300 -> VK_BLEND_FACTOR_SRC_COLOR;
            case 0x0301 -> VK_BLEND_FACTOR_ONE_MINUS_SRC_COLOR;
            case 0x0302 -> VK_BLEND_FACTOR_SRC_ALPHA;
            case 0x0303 -> VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA;
            case 0x0304 -> VK_BLEND_FACTOR_DST_ALPHA;
            case 0x0305 -> VK_BLEND_FACTOR_ONE_MINUS_DST_ALPHA;
            case 0x0306 -> VK_BLEND_FACTOR_DST_COLOR;
            case 0x0307 -> VK_BLEND_FACTOR_ONE_MINUS_DST_COLOR;
            case 0x0308 -> VK_BLEND_FACTOR_SRC_ALPHA_SATURATE;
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
                && view.texture().getWidth(0) == width && view.texture().getHeight(0) == height;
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
