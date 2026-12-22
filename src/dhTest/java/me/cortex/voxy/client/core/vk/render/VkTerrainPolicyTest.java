package me.cortex.voxy.client.core.vk.render;

import me.cortex.voxy.client.core.RenderProperties;
import me.cortex.voxy.client.core.gl.shader.ShaderLoader;
import me.cortex.voxy.client.core.gl.shader.ShaderType;
import me.cortex.voxy.client.core.vk.*;
import me.cortex.voxy.common.RenderingPolicy;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkBufferImageCopy;
import org.lwjgl.vulkan.VkClearColorValue;
import org.lwjgl.vulkan.VkImageSubresourceRange;

import java.util.List;

import static org.lwjgl.vulkan.VK10.*;

/** Test the actual opaque terrain defines, metadata routine and fragment shader on a Vulkan device. */
final class VkTerrainPolicyTest {
    private static final String AO = "VOXY_UPSTREAM_AO";
    private static final String CUTOUT = "VOXY_UPSTREAM_CUTOUT";

    static void run(VkFrameCtx ctx, VkDownloadStream down) {
        var props = new RenderProperties(true, true, false);
        var defaults = VkTerrainRenderer.opaqueDefines(props).build();
        if (defaults.containsKey(AO) != RenderingPolicy.upstreamAmbientOcclusion()
                || defaults.containsKey(CUTOUT) != RenderingPolicy.upstreamCutout())
            throw new AssertionError("Vulkan opaque terrain ignored rendering policy");
        for (boolean upstream : new boolean[]{false, true}) {
            var defines = VkTerrainRenderer.opaqueDefines(props)
                    .def("NO_SHADE_FACE_TINT", 1f).def("DOWN_FACE_TINT", .5f).def("UP_FACE_TINT", 1f)
                    .def("X_AXIS_FACE_TINT", .6f).def("Z_AXIS_FACE_TINT", .8f).def("ADJACENT_BLOCK_SHADE", .2f)
                    .build();
            if (upstream) {
                defines.put(AO, "");
                defines.put(CUTOUT, "");
            } else {
                defines.remove(AO);
                defines.remove(CUTOUT);
            }
            ShadercCompiler.compile(VkShaderSource.load("voxy:lod/gl46/quads3.vert", defines),
                    ShaderType.VERTEX, "opaque vertex policy");
            var fragment = VkShaderSource.load("voxy:lod/gl46/quads.frag", defines);
            cutout(ctx, down, fragment, upstream);
            metadata(ctx, down, defines.containsKey(AO));
        }
        System.out.println("PASS Vulkan opaque terrain policy, 64 alpha readbacks and 960 AO and corner metadata checks");
    }

    private static String shader(String name) {
        return ShaderLoader.parse("voxy:lod/" + name + ".glsl").replace("#version 460 core", "");
    }

    private static void metadata(VkFrameCtx ctx, VkDownloadStream down, boolean upstream) {
        String source = "#version 460 core\n" + (upstream ? "#define " + AO + "\n" : "")
                + shader("quad_format") + "\n" + shader("block_model") + """

                #define NO_SHADE_FACE_TINT 1.0
                #define DOWN_FACE_TINT 0.5
                #define UP_FACE_TINT 1.0
                #define X_AXIS_FACE_TINT 0.6
                #define Z_AXIS_FACE_TINT 0.8
                #define ADJACENT_BLOCK_SHADE 0.2
                BlockModel modelData[1];
                uint colourData[1];
                mat4 MVP;
                ivec3 baseSectionPos;
                vec4 getLighting(uint index) { return vec4(0.5); }
                """ + shader("quad_util") + """

                layout(local_size_x=1) in;
                layout(std430, binding=0) writeonly buffer Output { uint result[]; };
                void main() {
                    uint i = gl_GlobalInvocationID.x;
                    BlockModel model;
                    model.flagsA = ((i & 1u) << 3u) | ((i & 2u) << 5u) | (i & 4u);
                    model.colourTint = 0xffffffffu;
                    ivec2 quad = ivec2(0, i >= 240u ? 1024 : 0);
                    result[i] = makeRemainingAttributes(model, quad, (i / 48u) % 5u, (i / 8u) % 6u).z;
                }
                """;
        int count = 480;
        var pipeline = new VkShaderPipeline(ctx, "opaque metadata policy", source, 0, List.of(VkShaderPipeline.ssbo(0)));
        var out = new VkBuffer(ctx, count * 4);
        boolean[] done = {false};
        try {
            var cmd = ctx.cmd();
            pipeline.bind(cmd);
            try (var bind = pipeline.binder()) {
                bind.ssbo(0, out).push(cmd);
            }
            vkCmdDispatch(cmd, count, 1, 1);
            down.download(out, (ptr, bytes) -> {
                for (int i = 0; i < count; i++) {
                    boolean shaded = (i & 1) != 0, smooth = (i & 2) != 0, translucent = (i & 4) != 0;
                    int level = (i / 48) % 5, face = (i / 8) % 6;
                    int ambient = shaded && (upstream || smooth) ? 64 : 0;
                    int corner = i >= 240 && shaded && smooth ? 4096 : 0;
                    int expected = (face << 8) | corner | (translucent ? 0 : face | (level << 3) | ambient);
                    int word = MemoryUtil.memGetInt(ptr + i * 4L);
                    if (word != expected)
                        throw new AssertionError("Vulkan AO case " + i + " expected " + expected + " got " + word);
                }
                done[0] = true;
            });
            down.tick();
            ctx.finishCaptureBatch();
            if (!done[0]) throw new AssertionError("Missing Vulkan AO readback");
        } finally {
            pipeline.free();
            out.free();
        }
    }

    // Force mip 1 with a two-texel footprint. Red base and green mip separate alpha rejection from RGB.
    private static final String VERTEX = """
            #version 460 core
            layout(location=0) flat out uvec4 interData;
            layout(location=1) out vec2 uv;
            layout(location=2) out float viewDistance;
            layout(location=3) out vec3 cornerLight;
            void main() {
                vec2 corner = vec2((gl_VertexIndex << 1) & 2, gl_VertexIndex & 2);
                gl_Position = vec4(corner*2.0-1.0, 0.5, 1.0);
                uv = (corner-0.5)*vec2(768,512)+0.5;
                interData = uvec4(gl_InstanceIndex, 0xffffffffu, 0u, 0u);
                cornerLight = vec3(1.0);
                viewDistance = 64.0;
            }
            """;

    private static void cutout(VkFrameCtx ctx, VkDownloadStream down, String fragment, boolean upstream) {
        int format = VK_FORMAT_R8G8B8A8_UNORM;
        var atlas = new VkImage2D(ctx, 2, 2, 2, format, VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT,
                VK_IMAGE_ASPECT_COLOR_BIT, false);
        var target = new VkImage2D(ctx, 1, 1, 1, format, VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
                VK_IMAGE_ASPECT_COLOR_BIT, false);
        var scratch = new VkBuffer(ctx, 256).zero();
        var out = new VkBuffer(ctx, 32 * 4);
        long sampler = VkImage2D.createSampler(ctx.vk(), true, false);
        var desc = new VkShaderPipeline.GfxDesc();
        desc.name = "opaque cutout policy";
        desc.colorFormat = format;
        desc.depthTest = desc.depthWrite = false;
        desc.vertGlsl = VERTEX;
        desc.fragGlsl = fragment;
        desc.bindings = List.of(VkShaderPipeline.ubo(0), VkShaderPipeline.ssbo(3),
                VkShaderPipeline.sampler(8), VkShaderPipeline.sampler(10));
        var pipeline = new VkShaderPipeline(ctx, desc);
        int[] expected = new int[32];
        boolean[] finished = {false};
        try (var stack = MemoryStack.stackPush()) {
            var cmd = ctx.cmd();
            var clear = VkClearColorValue.calloc(stack);
            var range = VkImageSubresourceRange.calloc(1, stack);
            range.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
            var region = VkBufferImageCopy.calloc(1, stack);
            region.imageExtent().set(1, 1, 1);
            region.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            ctx.barrier(VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_UNIFORM_READ_BIT);
            int pos = 0;
            for (int base : new int[]{0, 25, 26, 255}) {
                for (int mip : new int[]{0, 127, 128, 255}) {
                    atlas.transition(VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                            VK_ACCESS_SHADER_READ_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
                    for (int level = 0; level <= 1; level++) {
                        clear.float32(0, 1 - level).float32(1, level).float32(3, (level == 0 ? base : mip) / 255f);
                        range.baseMipLevel(level);
                        vkCmdClearColorImage(cmd, atlas.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, clear, range);
                    }
                    int layout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
                    atlas.transition(layout, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
                            VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
                    for (int flag = 0; flag <= 1; flag++) {
                        target.transition(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL, VK_PIPELINE_STAGE_TRANSFER_BIT,
                                VK_ACCESS_TRANSFER_READ_BIT, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                                VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT);
                        ctx.passes().begin(cmd, VkRenderPasses.SETUP, target.view, format, 0, VK_FORMAT_UNDEFINED,
                                1, 1, 0, 0, 0, 0, 0, 0);
                        pipeline.bind(cmd);
                        VkCmd.setViewportScissor(cmd, 1, 1);
                        try (var bind = pipeline.binder()) {
                            bind.ubo(0, scratch).ssbo(3, scratch).sampler(8, atlas.view, sampler, layout)
                                    .sampler(10, atlas.view, sampler, layout).push(cmd);
                        }
                        vkCmdDraw(cmd, 3, 1, 0, flag);
                        ctx.passes().end(cmd);
                        target.transition(VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                                VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_READ_BIT);
                        region.bufferOffset(4L * pos);
                        vkCmdCopyImageToBuffer(cmd, target.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, out.buffer, region);
                        expected[pos++] = flag == 0 || (upstream ? base >= 26 : mip >= 128) ? 0x00ff00 : 0;
                    }
                }
            }
            down.download(out, (ptr, bytes) -> {
                for (int i = 0; i < expected.length; ++i) {
                    int rgb = MemoryUtil.memGetInt(ptr + i * 4L) & 0xffffff;
                    if (rgb != expected[i])
                        throw new AssertionError("Vulkan cutout upstream=" + upstream + " case " + i
                                + " expected " + expected[i] + " got " + rgb);
                }
                finished[0] = true;
            });
            down.tick();
            ctx.finishCaptureBatch();
            if (!finished[0]) throw new AssertionError("Missing Vulkan cutout readback");
        } finally {
            pipeline.free();
            scratch.free();
            out.free();
            atlas.free();
            target.free();
        }
    }
}
