package me.cortex.voxy.client.core.vk.render;

import me.cortex.voxy.client.core.TerrainShadowMap;
import me.cortex.voxy.client.core.VoxyRenderSystem;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.client.core.vk.VkBuffer;
import me.cortex.voxy.client.core.vk.VkFrameCtx;
import me.cortex.voxy.client.core.vk.VkShaderPipeline;
import me.cortex.voxy.client.core.vk.VkUploadStream;
import me.cortex.voxy.client.iris.IGetVoxyPatchData;
import me.cortex.voxy.client.iris.LeafLighting;
import me.cortex.voxy.client.iris.PackUniforms;
import me.cortex.voxy.common.Logger;
import net.irisshaders.iris.Iris;
import org.lwjgl.system.MemoryUtil;

import static org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;

/** Adapts Complementary's Voxy fragment entry point to the single Vulkan terrain target. */
final class VkPackLighting {
    private boolean shadowsEnabled;
    private IGetVoxyPatchData pipeline;
    private IrisShadowMaps maps;
    private IrisPackTextures textures;
    private PackUniforms uniforms;
    private VkBuffer buffer;
    private boolean waterEnabled;
    private boolean needsGaux2;
    private final TerrainShadowMap terrain;
    private TerrainShadowMap.Frame uploaded;
    private VkBuffer depths, transform;

    VkPackLighting(TerrainShadowMap terrain) {
        this.terrain = terrain;
    }

    // Called once per frame. Never reuse a borrowed image across a resize or a pack change.
    boolean refresh() {
        IGetVoxyPatchData active = null;
        if (IrisUtil.irisPipelineActive() && !Boolean.getBoolean("voxy.disablePackLighting")
                && Iris.getPipelineManager().getPipelineNullable() instanceof IGetVoxyPatchData data
                && data.voxy$getPatchData() != null) {
            active = data;
        }
        boolean enabled = active != null && !Boolean.getBoolean("voxy.disableDistantShadows");
        var shadows = enabled ? IrisShadowMaps.current() : null;
        if (active != pipeline) {
            String water = active == null ? null : active.voxy$getPatchData().getPatchTranslucentSource();
            needsGaux2 = water != null && water.contains("gaux2");
        }
        var current = active == null ? null : IrisPackTextures.current(needsGaux2);
        boolean changed = pipeline != active || shadowsEnabled != enabled || (maps == null) != (shadows == null)
                || textureMask(current) != textureMask(textures);
        shadowsEnabled = enabled;
        pipeline = active;
        textures = current;
        maps = shadows;
        if (changed) free();
        return changed;
    }

    private static int textureMask(IrisPackTextures set) {
        if (set == null) return 0;
        return (set.noise() == null ? 0 : 1) | (set.water() == null ? 0 : 2) | (set.gaux2() == null ? 0 : 4);
    }

    VkShaderPipeline opaque(VkFrameCtx ctx, VkShaderPipeline.GfxDesc base) {
        if (pipeline != null) {
            try {
                var patch = pipeline.voxy$getPatchData();
                String shader = patch.getPatchOpaqueSource();
                uniforms = new PackUniforms(pipeline.voxy$getCustomUniforms(), patch);
                if (buffer == null) buffer = new VkBuffer(ctx, uniforms.size());
                if (shadowsEnabled && depths == null) {
                    depths = new VkBuffer(ctx, (long) TerrainShadowMap.SIZE * TerrainShadowMap.SIZE
                            * TerrainShadowMap.LAYERS * Float.BYTES);
                    transform = new VkBuffer(ctx, 80);
                }
                var result = compile(ctx, base, shader, false);
                waterEnabled = textures != null && textures.noise() != null && textures.water() != null
                        && (!needsGaux2 || textures.gaux2() != null) && patch.getPatchTranslucentSource() != null;
                Logger.info("Voxy Vulkan terrain is using the Iris pack lighting shader, shadow maps=" + (maps != null));
                return result;
            } catch (Exception | LinkageError failure) {
                Logger.warn("Voxy could not compile the Iris terrain shader. Using default lighting.", failure);
                free();
            }
        }
        return new VkShaderPipeline(ctx, base);
    }

    VkShaderPipeline translucent(VkFrameCtx ctx, VkShaderPipeline.GfxDesc base) {
        if (waterEnabled) {
            try {
                var result = compile(ctx, base, pipeline.voxy$getPatchData().getPatchTranslucentSource(), true);
                if (base.name.equals("terrain-translucent-fluid")) Logger.info("Voxy Vulkan water uses Iris pack lighting");
                return result;
            } catch (RuntimeException | LinkageError failure) {
                Logger.warn("Voxy could not compile the translucent Iris shader. Using default lighting.", failure);
                waterEnabled = false;
            }
        }
        return new VkShaderPipeline(ctx, base);
    }

    private VkShaderPipeline compile(VkFrameCtx ctx, VkShaderPipeline.GfxDesc base, String shader, boolean translucent) {
        var desc = base.copy();
        desc.bindings.add(VkShaderPipeline.ubo(13));
        if (shadowsEnabled) {
            desc.bindings.add(VkShaderPipeline.ssbo(20));
            desc.bindings.add(VkShaderPipeline.ubo(21));
        }
        if (maps != null) {
            desc.bindings.add(VkShaderPipeline.sampler(14));
            desc.bindings.add(VkShaderPipeline.sampler(15));
            desc.bindings.add(VkShaderPipeline.sampler(16));
        }
        if (textures != null && textures.noise() != null) desc.bindings.add(VkShaderPipeline.sampler(17));
        if (translucent) {
            if (desc.bindings.stream().noneMatch(b -> b.binding() == 12)) desc.bindings.add(VkShaderPipeline.sampler(12));
            desc.bindings.add(VkShaderPipeline.sampler(18));
            desc.bindings.add(VkShaderPipeline.sampler(19));
            if (needsGaux2) desc.bindings.add(VkShaderPipeline.sampler(22));
        }
        desc.vertGlsl = patched(base.vertGlsl);
        desc.fragGlsl = patched(base.fragGlsl) + fragment(shader, translucent);
        return new VkShaderPipeline(ctx, desc);
    }

    private static String patched(String source) {
        // The pack uses derivatives. Early helper exits also break MoltenVK when the pack discards fragments.
        return source.replace("#version 460 core", "#version 460 core\n#define PATCHED_SHADER\n#define PATCHED_SHADER_ALLOW_DERIVATIVES\n#define VOXY_WATER_VANILLA");
    }

    private String fragment(String source, boolean translucent) {
        // Iris's OpenGL patch sees forward depth. Vulkan's Voxy pass uses reversed depth.
        String pack = source.replace("gl_FragCoord.z", "(1.0 - gl_FragCoord.z)")
                .replace("miplevel", "max(0.0, textureQueryLod(blockModelAtlas, uv).x)")
                .replace("TAAJitter(screenPos.xy, -0.5)", "screenPos.xy")
                .replace("TAAJitter(screenPosT.xy, -0.5)", "screenPosT.xy")
                .replace("texture(depthtex, refPos.xy).r", "(1.0 - texture(depthtex, refPos.xy).r)")
                .replace("texelFetch(vxDepthTexOpaque, texelCoord, 0).r", "(1.0 - texelFetch(vxDepthTexOpaque, texelCoord, 0).r)")
                .replaceAll("layout\\s*\\(location\\s*=\\s*[01]\\)\\s*out vec4 gbufferData", "vec4 gbufferData")
                .replace("void voxy_emitFragment", "void voxy_packFragment")
                .replace("texture(colortex18, screenSpaceShadowPos.xy).r",
                        !shadowsEnabled ? "1.0" : "voxyShadow(playerPos, worldGeoNormal, shadowMapBias)");
        if (!translucent) pack = LeafLighting.matchTransmission(pack);
        if (translucent && shadowsEnabled) {
            pack = pack.replace("shadowMult *= skyLightShadowMult;", "shadowMult *= skyLightShadowMult * voxyShadow(playerPos, worldGeoNormal, shadowMapBias);");
        }
        return "\nlayout(std140, binding=13) uniform PackUniforms " + uniforms.layout() + ";\n"
                + "#define tex blockModelAtlas\n"
                + (uniforms.layout().matches("(?s).*\\bmat4\\s+vxProj\\b.*") ? "#define VX_LEAF_PROJECTION\n" : "")
                + (translucent ? WATER_INPUTS : "")
                + (translucent && needsGaux2 ? "layout(binding=22) uniform sampler2D gaux2;\n" : "")
                + (textures != null && textures.noise() != null ? "layout(binding=17) uniform sampler2D noisetex;\n" : "")
                + (shadowsEnabled ? TERRAIN_SHADER + (maps == null ? "" : "#define VX_SHADOW_MAPS\n") + SHADOW_SHADER : "")
                + LeafLighting.GLSL + pack + """

                layout(location=0) out vec4 voxyLit;
                void voxy_emitFragment(VoxyFragmentParameters p) {
                    #ifndef TRANSLUCENT
                    if ((interData.x & 2u) != 0u) {
                        // The vertex shader stores adjacent shade in the low byte.
                        // Zero means smooth lighting is off. Biome tint alpha is always opaque.
                        uint shadeByte = interData.w & 255u;
                        float shade = shadeByte == 0u ? 1.0 : float(shadeByte) / 255.0;
                        float pixels = 3.5;
                        #ifdef VX_LEAF_PROJECTION
                        pixels = abs(vxProj[1][1]) * float(textureSize(depthTex, 0).y)
                                / max(2.0 * viewDistance, 0.001);
                        #endif
                        float light = vxLeafLight(p.face, p.lightMap.y, shade);
                        // At intermediate sizes the mip has lost detail but
                        // the eye can still separate the top and side faces.
                        // Larger faces already resolve their own texture.
                        float gain = mix(0.18, 0.62, smoothstep(2.1, 3.0, pixels))
                                * (1.0 - smoothstep(3.2, 4.65, pixels));
                        p.tinting.a = shade;
                        p.sampledColour.rgb *= mix(1.0, light, gain * smoothstep(0.85, 1.8, pixels));
                    }
                    #endif
                    voxy_packFragment(p);
                    #ifdef TRANSLUCENT
                    voxyLit = gbufferData0;
                    #else
                    // The SSAO pass expects metadata in alpha. The pack has already shaded the face.
                    // Bit 7 survives in the opaque attachment until history resolve.
                    uint leaf = (interData.x & 2u) << 6u;
                    voxyLit = vec4(gbufferData0.rgb, float(p.face | 8u | leaf) / 255.0);
                    #endif
                }
                """;
    }

    // Use the matching opaque Voxy images for screen-space reflections. The Iris
    // final pass has already run, and its color history only contains near terrain.
    private static final String WATER_INPUTS = """
            #ifdef TRANSLUCENT_BEHIND_WATER
            #define vxDepthTexOpaque opaqueDepthCopy
            #else
            layout(binding=12) uniform sampler2D vxDepthTexOpaque;
            #endif
            layout(binding=18) uniform sampler2D gaux4;
            layout(binding=19) uniform sampler2D colortex19;
            """;

    // Complementary normally reads its previous deferred pass. That pass cannot see
    // Voxy's separate depth buffer. Use the pack's shadow projection and distortion here.
    private static final String TERRAIN_SHADER = """
            layout(std430, binding=20) readonly buffer TerrainDepth { float vxDepths[]; };
            layout(std140, binding=21) uniform TerrainLight { mat4 vxTerrainTransform; float vxShadowRange; };
            """ + TerrainShadowMap.GLSL;
    private static final String SHADOW_SHADER = """
            #ifdef VX_SHADOW_MAPS
            layout(binding=14) uniform sampler2DShadow voxyShadow0;
            layout(binding=15) uniform sampler2DShadow voxyShadow1;
            layout(binding=16) uniform sampler2D voxyShadowColor;
            float vxDirect(vec3 pos, vec3 normal, float bias) {
                if (voxyShadowRange <= 0.0) return 1.0;
                vec3 p = (shadowProjection * shadowModelView * vec4(pos + normal * 0.15, 1.0)).xyz;
                p.xy /= mix(1.0, length(p.xy), bias);
                p.z *= 0.2;
                float edge = max(abs(p.x), abs(p.y));
                if (edge >= 1.0 || abs(p.z) >= 1.0) return 1.0;
                p = p * 0.5 + 0.5;
                p.z -= 0.00015;
                vec2 radius = 0.65 / vec2(textureSize(voxyShadow0, 0));
                float direct = 0.25 * (texture(voxyShadow0, p + vec3(radius, 0.0))
                                   + texture(voxyShadow0, p - vec3(radius, 0.0))
                                   + texture(voxyShadow0, p + vec3(radius.x, -radius.y, 0.0))
                                   + texture(voxyShadow0, p + vec3(-radius.x, radius.y, 0.0)));
                float transmitted = texture(voxyShadow1, p) * dot(texture(voxyShadowColor, p.xy).rgb, vec3(0.2126, 0.7152, 0.0722));
                return mix(max(0.02, mix(transmitted, 1.0, direct)), 1.0, smoothstep(0.97, 1.0, edge));
            }
            #endif
            float voxyShadow(vec3 pos, vec3 normal, float bias) {
                float fade = smoothstep(0.82 * vxShadowRange, 1.26 * vxShadowRange, length(pos.xz));
                float direct = 1.0;
                #ifdef VX_SHADOW_MAPS
                if (fade < 1.0) direct = vxDirect(pos, normal, bias);
                #endif
                return fade > 0.0 ? mix(direct, vxTerrainShadow(pos, normal), fade) : direct;
            }
            """;

    void upload(VkUploadStream stream, VkViewport viewport) {
        if (buffer == null) return;
        uniforms.update(stream.upload(buffer, 0, buffer.size()), viewport);
        if (depths != null) {
            var frame = terrain.update(viewport.cameraX, viewport.cameraY, viewport.cameraZ);
            if (frame != null && frame != uploaded) {
                MemoryUtil.memFloatBuffer(stream.upload(depths, 0, depths.size()), frame.depth().length).put(frame.depth());
                uploaded = frame;
            }
            long ptr = stream.upload(transform, 0, transform.size());
            terrain.transform(viewport.cameraX, viewport.cameraY, viewport.cameraZ).getToAddress(ptr);
            float range = PackUniforms.shadowRange();
            MemoryUtil.memPutFloat(ptr + 64, range > 0 ? range : VoxyRenderSystem.getVanillaRenderDistance());
        }
        stream.commit();
    }

    void bind(VkShaderPipeline.Binder binder, VkViewport viewport, long sampler, boolean translucent) {
        binder.ubo(13, buffer);
        if (depths != null) binder.ssbo(20, depths).ubo(21, transform);
        if (textures != null && textures.noise() != null) {
            binder.sampler(17, textures.noise().view(), textures.noise().sampler(), IrisShadowMaps.LAYOUT);
        }
        if (maps != null) {
            binder.sampler(14, maps.depth0(), maps.depthSampler(), IrisShadowMaps.LAYOUT)
                    .sampler(15, maps.depth1(), maps.depthSampler1(), IrisShadowMaps.LAYOUT)
                    .sampler(16, maps.color0(), maps.colorSampler(), IrisShadowMaps.LAYOUT);
        }
        if (translucent) {
            binder.sampler(18, textures.water().view(), textures.water().sampler(), IrisShadowMaps.LAYOUT)
                    .sampler(19, viewport.colour.view, sampler, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            if (needsGaux2) {
                var gaux2 = textures.gaux2();
                binder.sampler(22, gaux2.view(), gaux2.sampler(), IrisShadowMaps.LAYOUT);
            }
        }
    }

    void free() {
        if (depths != null) depths.free();
        if (transform != null) transform.free();
        depths = transform = null;
        uploaded = null;
        if (buffer != null) buffer.free();
        buffer = null;
        uniforms = null;
        waterEnabled = false;
    }
}
