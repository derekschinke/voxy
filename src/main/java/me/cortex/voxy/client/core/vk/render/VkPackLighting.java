package me.cortex.voxy.client.core.vk.render;

import me.cortex.voxy.client.core.TerrainShadowMap;
import me.cortex.voxy.client.core.VoxyRenderSystem;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.client.core.vk.VkBuffer;
import me.cortex.voxy.client.core.vk.VkFrameCtx;
import me.cortex.voxy.client.core.vk.VkShaderPipeline;
import me.cortex.voxy.client.core.vk.VkUploadStream;
import me.cortex.voxy.client.core.vk.VkViewJitter;
import me.cortex.voxy.client.iris.IGetVoxyPatchData;
import me.cortex.voxy.client.iris.LeafLighting;
import me.cortex.voxy.client.iris.PackUniforms;
import me.cortex.voxy.common.Logger;
import net.irisshaders.iris.Iris;
import org.lwjgl.system.MemoryUtil;

import java.util.regex.Pattern;

/** Adapts the active pack's Voxy fragment entry point to the Vulkan terrain targets. */
final class VkPackLighting {
    private boolean materialEnabled;
    private boolean shadowsEnabled;
    private IGetVoxyPatchData pipeline;
    private IrisShadowMaps maps;
    private IrisPackTextures opaqueTextures, translucentTextures;
    private IrisPackBuffers storage;
    private PackUniforms uniforms;
    private VkBuffer buffer;
    private VkShaderPipeline jitter;
    private boolean waterEnabled;
    private final TerrainShadowMap terrain;
    private TerrainShadowMap.Frame uploaded;
    private VkBuffer depths, transform;

    VkPackLighting(TerrainShadowMap terrain) {
        this.terrain = terrain;
    }

    // Called once per frame. Never reuse a borrowed image across a resize or a pack change.
    boolean refresh(boolean beforeDeferred) {
        IGetVoxyPatchData active = null;
        if (IrisUtil.irisPipelineActive() && !Boolean.getBoolean("voxy.disablePackLighting")
                && Iris.getPipelineManager().getPipelineNullable() instanceof IGetVoxyPatchData data
                && data.voxy$getPatchData() != null && data.voxy$getPatchData().getPatchOpaqueSource() != null) {
            active = data;
        }
        boolean enabled = active != null && !Boolean.getBoolean("voxy.disableDistantShadows")
                && active.voxy$getPatchData().getPatchOpaqueSource().contains("screenSpaceShadowPos");
        var shadows = enabled ? IrisShadowMaps.current() : null;
        boolean material = active != null && beforeDeferred;
        boolean changed = materialEnabled != material || pipeline != active || shadowsEnabled != enabled
                || (maps == null) != (shadows == null);
        materialEnabled = material;
        shadowsEnabled = enabled;
        pipeline = active;
        maps = shadows;
        if (changed) free();
        return changed;
    }

    VkShaderPipeline opaque(VkFrameCtx ctx, VkShaderPipeline.GfxDesc base) {
        if (pipeline != null) {
            try {
                var patch = pipeline.voxy$getPatchData();
                String shader = patch.getPatchOpaqueSource();
                uniforms = new PackUniforms(pipeline.voxy$getCustomUniforms(), patch);
                storage = new IrisPackBuffers(patch);
                if (buffer == null) buffer = new VkBuffer(ctx, uniforms.size());
                if (shadowsEnabled && depths == null) {
                    depths = new VkBuffer(ctx, (long) TerrainShadowMap.SIZE * TerrainShadowMap.SIZE
                            * TerrainShadowMap.LAYERS * Float.BYTES);
                    transform = new VkBuffer(ctx, 80);
                }
                if (jitter != null) jitter.free();
                jitter = null;
                var shift = patch.getTAAShift();
                jitter = VkViewJitter.compile(ctx, materialEnabled, uniforms.layout(),
                        shift == null ? null : PackUniforms.removeDeclarations(shift, uniforms.layout()));
                var result = compile(ctx, base, shader, false);
                waterEnabled = patch.getPatchTranslucentSource() != null;
                Logger.info("Voxy Vulkan terrain is using the Iris pack lighting shader, samplers="
                        + opaqueTextures.names() + ", additional terrain shadow maps=" + (maps != null));
                return result;
            } catch (Exception | LinkageError failure) {
                Logger.warn("Voxy could not compile the Iris terrain shader. Using default lighting.", failure);
                free();
            }
        }
        return new VkShaderPipeline(ctx, base);
    }

    VkShaderPipeline translucent(VkFrameCtx ctx, VkShaderPipeline.GfxDesc base) {
        if (materialEnabled && pipeline.voxy$getPatchData().getPatchTranslucentSource() == null) {
            // Desktop Voxy keeps its built-in translucent shader when only opaque is patched.
            var standard = base.copy();
            VkIrisTerrain.configure(standard, true, pipeline.voxy$getPatchData());
            return new VkShaderPipeline(ctx, standard);
        }
        if (waterEnabled) {
            try {
                var result = compile(ctx, base, pipeline.voxy$getPatchData().getPatchTranslucentSource(), true);
                if (base.name.equals("terrain-translucent-fluid")) Logger.info("Voxy Vulkan water uses Iris pack lighting, samplers=" + translucentTextures.names());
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
        if (materialEnabled) VkIrisTerrain.configure(desc, translucent, pipeline.voxy$getPatchData());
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
        if (translucent && desc.bindings.stream().noneMatch(b -> b.binding() == 12)) {
            desc.bindings.add(VkShaderPipeline.sampler(12));
        }
        desc.vertGlsl = patched(base.vertGlsl);
        desc.fragGlsl = patched(base.fragGlsl) + fragment(shader, translucent, desc);
        return new VkShaderPipeline(ctx, desc);
    }

    private static String patched(String source) {
        // The pack uses derivatives. Early helper exits also break MoltenVK when the pack discards fragments.
        return source.replace("#version 460 core", "#version 460 core\n#define PATCHED_SHADER\n#define PATCHED_SHADER_ALLOW_DERIVATIVES\n#define VOXY_WATER_VANILLA");
    }

    private String fragment(String source, boolean translucent, VkShaderPipeline.GfxDesc desc) {
        // Iris's OpenGL patch sees forward depth. Vulkan's Voxy pass uses reversed depth.
        // OpenGL permits a parameter named sampler. Vulkan GLSL reserves it as a type.
        String pack = source.replaceAll("\\bsampler\\b", "voxySamplerParam")
                .replace("gl_FragCoord", "(vec4(gl_FragCoord.xy, 1.0 - gl_FragCoord.z, gl_FragCoord.w))")
                .replaceAll("\\bmiplevel\\b", "max(0.0, textureQueryLod(blockModelAtlas, uv).x)")
                .replaceAll("\\b(?:texture|texture2D)\\s*\\(\\s*" + DEPTH_ARGUMENT, "vxReadDepth($1,")
                .replaceAll("\\b(?:textureLod|texture2DLod)\\s*\\(\\s*" + DEPTH_ARGUMENT, "vxReadDepthLod($1,")
                .replaceAll("\\btexelFetch\\s*\\(\\s*" + DEPTH_ARGUMENT, "vxFetchDepth($1,")
                .replace("void voxy_emitFragment", "void voxy_packFragment")
                .replace("texture(colortex18, screenSpaceShadowPos.xy).r",
                        !shadowsEnabled ? "1.0" : "voxyShadow(playerPos, worldGeoNormal, shadowMapBias)");
        if (!materialEnabled) {
            pack = pack.replace("TAAJitter(screenPos.xy, -0.5)", "screenPos.xy")
                    .replace("TAAJitter(screenPosT.xy, -0.5)", "screenPosT.xy");
        }
        if (!translucent) pack = LeafLighting.matchTransmission(pack);
        if (translucent && shadowsEnabled) {
            pack = pack.replace("shadowMult *= skyLightShadowMult;", "shadowMult *= skyLightShadowMult * voxyShadow(playerPos, worldGeoNormal, shadowMapBias);");
        }
        String output = "";
        if (!materialEnabled) {
            // Only the late fallback needs to collapse the pack's targets to one color.
            var outputs = OUTPUT.matcher(pack);
            while (outputs.find()) {
                if ("0".equals(outputs.group(1))) output = outputs.group(2);
            }
            if (output.isEmpty()) throw new IllegalArgumentException("Missing Voxy fragment output at location 0");
            pack = outputs.replaceAll("vec4 $2");
        }
        var textures = new IrisPackTextures(pipeline.voxy$getPatchData(), pack, translucent,
                materialEnabled, storage.nextBinding(), desc);
        pack = PackUniforms.removeDeclarations(pack, uniforms.layout());
        if (translucent) translucentTextures = textures;
        else opaqueTextures = textures;
        return "\nlayout(std140, binding=13) uniform PackUniforms " + uniforms.layout() + ";\n"
                + (materialEnabled ? "" : "#define VX_LATE_COLOR " + output + "\n")
                + (uniforms.layout().matches("(?s).*\\bmat4\\s+vxProj\\b.*") ? "#define VX_LEAF_PROJECTION\n" : "")
                + (translucent ? WATER_INPUTS : "")
                + DEPTH_READS + storage.layout(desc) + textures.layout()
                + (shadowsEnabled ? TERRAIN_SHADER + (maps == null ? "" : "#define VX_SHADOW_MAPS\n") + SHADOW_SHADER : "")
                + LeafLighting.GLSL + pack + """

                #ifdef VX_LATE_COLOR
                layout(location=0) out vec4 voxyLit;
                #endif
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
                    #ifdef VX_LATE_COLOR
                    #ifdef TRANSLUCENT
                    voxyLit = VX_LATE_COLOR;
                    #else
                    // The SSAO pass expects metadata in alpha. The pack has already shaded the face.
                    // Bit 7 survives in the opaque attachment until history resolve.
                    uint leaf = (interData.x & 2u) << 6u;
                    voxyLit = vec4(VX_LATE_COLOR.rgb, float(p.face | 8u | leaf) / 255.0);
                    #endif
                    #endif
                }
                """;
    }

    private static final Pattern OUTPUT = Pattern.compile(
            "layout\\s*\\(\\s*location\\s*=\\s*(\\d+)\\s*\\)\\s*out\\s+vec4\\s+(\\w+)");
    private static final String DEPTH_ARGUMENT = "(depthtex[012]?|vxDepthTexOpaque|vxDepthTexTrans)\\s*,";
    private static final String DEPTH_READS = """
            #define shadow2D(s,c) vec4(texture(s,c))
            vec4 vxForwardDepth(vec4 sampleValue) {
                sampleValue.r = 1.0 - sampleValue.r;
                return sampleValue;
            }
            vec4 vxReadDepth(sampler2D s, vec2 p) { return vxForwardDepth(texture(s,p)); }
            vec4 vxReadDepth(sampler2D s, vec2 p, float b) { return vxForwardDepth(texture(s,p,b)); }
            vec4 vxReadDepthLod(sampler2D s, vec2 p, float l) { return vxForwardDepth(textureLod(s,p,l)); }
            vec4 vxFetchDepth(sampler2D s, ivec2 p, int l) { return vxForwardDepth(texelFetch(s,p,l)); }
            """;
    private static final String WATER_INPUTS = """
            #ifdef TRANSLUCENT_BEHIND_WATER
            #define vxOpaqueSnapshot opaqueDepthCopy
            #else
            layout(binding=12) uniform sampler2D vxOpaqueSnapshot;
            #endif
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
        if (buffer == null) {
            viewport.jitter.update(null, null);
            return;
        }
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
        viewport.jitter.update(jitter, buffer);
    }

    void bind(VkShaderPipeline.Binder binder, VkViewport viewport, long sampler, boolean translucent) {
        binder.ubo(13, buffer);
        storage.bind(binder);
        if (depths != null) binder.ssbo(20, depths).ubo(21, transform);
        (translucent ? translucentTextures : opaqueTextures).bind(binder, sampler);
        if (maps != null) {
            binder.sampler(14, maps.depth0(), maps.depthSampler(), IrisShadowMaps.LAYOUT)
                    .sampler(15, maps.depth1(), maps.depthSampler1(), IrisShadowMaps.LAYOUT)
                    .sampler(16, maps.color0(), maps.colorSampler(), IrisShadowMaps.LAYOUT);
        }
    }

    void free() {
        if (jitter != null) jitter.free();
        jitter = null;
        if (depths != null) depths.free();
        if (transform != null) transform.free();
        depths = transform = null;
        uploaded = null;
        if (buffer != null) buffer.free();
        buffer = null;
        uniforms = null;
        storage = null;
        opaqueTextures = translucentTextures = null;
        waterEnabled = false;
    }
}
