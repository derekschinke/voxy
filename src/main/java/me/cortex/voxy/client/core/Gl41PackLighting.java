package me.cortex.voxy.client.core;

import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.client.iris.IGetVoxyPatchData;
import me.cortex.voxy.client.iris.PackUniforms;
import me.cortex.voxy.client.iris.VoxyUniforms;
import me.cortex.voxy.client.iris.IrisShaderPatch;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.world.WorldEngine;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import net.caffeinemc.mods.sodium.client.render.viewport.CameraTransform;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import static org.lwjgl.opengl.GL41C.*;

/** Pack programs and bindings for the OpenGL 4.1 terrain renderer. */
final class Gl41PackLighting implements AutoCloseable {
    // The renderer reserves texture units 0 and 1 for the lightmap and block atlas.
    private static final int BLOCK = 3;
    private static final int FIRST_UNIT = 2;
    private final Map<Object, Gl41PackTargets> viewTargets = new java.util.IdentityHashMap<>();
    private Gl41PackTargets targets;
    private final Map<Integer, List<Binding>> bindings = new LinkedHashMap<>();
    private int[] oldTextures, oldSamplers, textureTargets;
    private IrisShaderPatch patch;
    private int oldBuffer, oldIndexed, oldProgram, boundUnits;
    private long oldOffset, oldSize;
    private boolean bound, reversed, zeroToOne, enabled, targetsFailed;
    private int opaque, water, buffer;
    private ByteBuffer staging;
    private Object pipeline;
    private Gl41PackTextures textures;
    private PackUniforms uniforms;
    final TerrainShadowMap shadows;
    private final float[] shadowTransform = new float[16];
    private TerrainShadowMap.Frame uploaded;
    private int terrainDepth;
    private Matrix4f projection;
    private int depthProgram, maskProgram;

    Matrix4fc projection() {
        return projection;
    }

    Gl41PackLighting(WorldEngine world) {
        shadows = new TerrainShadowMap(world);
    }

    void refresh(ChunkRenderMatrices matrices, CameraTransform camera) {
        enabled = false;
        if (!IrisUtil.IRIS_INSTALLED || !Gl41VoxyFrame.enabled()) return;
        try {
            if (IrisUtil.irisShadowActive()) return;
            if (!IrisUtil.irisPipelineActive()) {
                resetPack();
                return;
            }
            refreshPack(matrices, camera);
        } catch (RuntimeException | LinkageError failure) {
            Logger.warn("Voxy could not load OpenGL 4.1 pack lighting. Using terrain lighting.", failure);
            releasePrograms();
        }
    }

    private void refreshPack(ChunkRenderMatrices matrices, CameraTransform camera) {
        var current = Iris.getPipelineManager().getPipelineNullable();
        if (!(current instanceof IrisRenderingPipeline iris) || !(current instanceof IGetVoxyPatchData data)
                || data.voxy$getPatchData() == null) {
            resetPack();
            return;
        }
        // Retry a failed program only when Iris has replaced its pipeline.
        if (pipeline == current && opaque == 0) return;
        int compare = glGetInteger(GL_DEPTH_FUNC);
        reversed = compare == GL_GEQUAL || compare == GL_GREATER;
        zeroToOne = Gl41VoxyFrame.zeroToOne();
        if (current != pipeline) {
            pipeline = current;
            releasePrograms();
            patch = data.voxy$getPatchData();
            patch.validateOpenGlBlendLimits();
            var storage = patch.getSSBOs();
            // Index -1 is a shared GLSL header, not a buffer binding.
            String header = storage.remove(-1);
            if (!storage.isEmpty()) {
                throw new IllegalArgumentException("Iris storage buffer bindings " + storage.keySet()
                        + " require shader storage support unavailable on OpenGL 4.1");
            }
            if (header == null) header = "";
            else header += "\n";
            boolean maps = iris.hasShadowRenderTargets();
            uniforms = new PackUniforms(data.voxy$getCustomUniforms(), patch);
            int units = Math.min(glGetInteger(GL_MAX_TEXTURE_IMAGE_UNITS),
                    glGetInteger(GL_MAX_COMBINED_TEXTURE_IMAGE_UNITS) - Gl41LookupTexture.RESERVED_UNITS) - FIRST_UNIT;
            oldTextures = new int[units];
            textureTargets = new int[units];
            oldSamplers = new int[units];
            opaque = compile(header + patch.getPatchOpaqueSource(), false, maps, patch.getTAAShift());
            if (patch.getPatchTranslucentSource() != null) {
                water = compile(header + patch.getPatchTranslucentSource(), true, maps, patch.getTAAShift());
            }
            var requested = new LinkedHashSet<String>();
            for (var program : bindings.values()) {
                for (var binding : program) {
                    if (binding.type != null) requested.add(binding.name);
                }
            }
            textures = new Gl41PackTextures(iris, requested);
            if (patch.emitToVanillaDepth()) {
                depthProgram = Gl41TerrainRenderer.linkProgram(DEPTH_VERTEX, DEPTH_FRAGMENT);
            }
            if (patch.skipShaderDepthHackFix()) {
                maskProgram = Gl41TerrainRenderer.linkProgram(DEPTH_VERTEX, MASK_FRAGMENT);
            }
            staging = MemoryUtil.memAlloc(uniforms.size());
            buffer = glGenBuffers();
            Logger.info("Voxy OpenGL 4.1 uses Iris pack lighting, shadow maps=" + maps
                    + ", reversed=" + reversed + ", zeroToOne=" + zeroToOne
                    + ", water=" + (water != 0) + ", opaque targets=" + java.util.Arrays.toString(patch.getOpqaueTargets())
                    + ", translucent targets=" + java.util.Arrays.toString(patch.getTranslucentTargets()));
        }
        targets = viewTargets.computeIfAbsent(Gl41VoxyFrame.currentEye(), ignored -> new Gl41PackTargets());
        var shadowFrame = shadows.update(camera.x, camera.y, camera.z);
        if (shadowFrame != null && shadowFrame != uploaded) {
            uploadTerrainDepth(shadowFrame.depth());
            uploaded = shadowFrame;
        }
        shadows.transform(camera.x, camera.y, camera.z).get(shadowTransform);
        var properties = new RenderProperties(zeroToOne, reversed, false);
        projection = VoxyRenderSystem.computeProjectionMat(properties,
                matrices.projection(), Gl41VoxyFrame.nearPlane(), Gl41VoxyFrame.farPlane());
        var forward = VoxyUniforms.toPackProjection(properties, new Matrix4f(projection));
        Gl41VoxyFrame.setMatrices(forward, matrices.modelView());
        uniforms.updateGl41(MemoryUtil.memAddress(staging), forward, matrices.modelView());
        int previous = glGetInteger(GL_UNIFORM_BUFFER_BINDING);
        try {
            glBindBuffer(GL_UNIFORM_BUFFER, buffer);
            glBufferData(GL_UNIFORM_BUFFER, staging, GL_STREAM_DRAW);
        } finally {
            glBindBuffer(GL_UNIFORM_BUFFER, previous);
        }
        enabled = true;
    }

    private void uploadTerrainDepth(float[] depth) {
        int previous = glGetInteger(GL_TEXTURE_BINDING_2D);
        int unpack = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
        int alignment = glGetInteger(GL_UNPACK_ALIGNMENT);
        int rowLength = glGetInteger(GL_UNPACK_ROW_LENGTH);
        int skipRows = glGetInteger(GL_UNPACK_SKIP_ROWS);
        int skipPixels = glGetInteger(GL_UNPACK_SKIP_PIXELS);
        int swap = glGetInteger(GL_UNPACK_SWAP_BYTES);
        try {
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
            glPixelStorei(GL_UNPACK_ALIGNMENT, Float.BYTES);
            glPixelStorei(GL_UNPACK_ROW_LENGTH, 0);
            glPixelStorei(GL_UNPACK_SKIP_ROWS, 0);
            glPixelStorei(GL_UNPACK_SKIP_PIXELS, 0);
            glPixelStorei(GL_UNPACK_SWAP_BYTES, GL_FALSE);
            int width = TerrainShadowMap.SIZE;
            int height = width * TerrainShadowMap.LAYERS;
            if (terrainDepth == 0) {
                terrainDepth = glGenTextures();
                glBindTexture(GL_TEXTURE_2D, terrainDepth);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
                glTexImage2D(GL_TEXTURE_2D, 0, GL_R32F, width, height, 0, GL_RED, GL_FLOAT, depth);
            } else {
                glBindTexture(GL_TEXTURE_2D, terrainDepth);
                glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, width, height, GL_RED, GL_FLOAT, depth);
            }
        } finally {
            glPixelStorei(GL_UNPACK_SWAP_BYTES, swap);
            glPixelStorei(GL_UNPACK_SKIP_PIXELS, skipPixels);
            glPixelStorei(GL_UNPACK_SKIP_ROWS, skipRows);
            glPixelStorei(GL_UNPACK_ROW_LENGTH, rowLength);
            glPixelStorei(GL_UNPACK_ALIGNMENT, alignment);
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, unpack);
            glBindTexture(GL_TEXTURE_2D, previous);
        }
    }

    private int compile(String source, boolean translucent, boolean shadows, String jitter) {
        // Two pack stages can use the same shadow image in different modes.
        var samplerTypes = new LinkedHashMap<String, String>();
        if (patch.getSamplerSet() != null) samplerTypes.putAll(patch.getSamplerSet());
        PackUniforms.discoverSamplers(samplerTypes, source);
        source = PackUniforms.removeDeclarations(source, uniforms.layout());
        if (jitter != null) jitter = PackUniforms.removeDeclarations(jitter, uniforms.layout());
        String shift = jitter == null || jitter.isBlank() ? null
                : "layout(std140) uniform PackUniforms " + uniforms.layout() + ";\nvec2 vxShift() " + jitter + "\n";
        int program = Gl41TerrainRenderer.createProgram(
                Gl41PackShader.fragment(source, uniforms.layout(), translucent, shadows, samplerTypes), shift);
        Gl41Diagnostics.name(program, translucent ? "Voxy Iris water" : "Voxy Iris opaque");
        int index = glGetUniformBlockIndex(program, "PackUniforms");
        if (index != GL_INVALID_INDEX && glGetActiveUniformBlocki(program, index, GL_UNIFORM_BLOCK_DATA_SIZE) > uniforms.size()) {
            glDeleteProgram(program);
            throw new IllegalStateException("OpenGL pack uniform layout does not fit the Voxy buffer");
        }
        if (index != GL_INVALID_INDEX) glUniformBlockBinding(program, index, BLOCK);
        var names = new ArrayList<>(samplerTypes.keySet());
        names.addAll(List.of("vxLoadedDepth", "vxShadow0", "vxShadow1", "vxShadowColor", "vxTerrainDepth"));
        var active = new ArrayList<Binding>();
        for (String name : names) {
            int location = glGetUniformLocation(program, name);
            if (location < 0) continue;
            Binding binding = binding(name, samplerTypes.get(name), translucent);
            int existing = active.indexOf(binding);
            int unit = switch (binding.name) {
                case "tex" -> 1;
                case "lightmap" -> 0;
                default -> FIRST_UNIT + (existing < 0 ? active.size() : existing);
            };
            if (unit >= FIRST_UNIT + oldTextures.length) {
                glDeleteProgram(program);
                throw new IllegalArgumentException("Too many active Voxy samplers on OpenGL 4.1");
            }
            glProgramUniform1i(program, location, unit);
            if (unit >= FIRST_UNIT && existing < 0) active.add(binding);
        }
        bindings.put(program, active);
        return program;
    }

    boolean active() {
        return enabled;
    }

    int width() { return targets.width(); }
    int height() { return targets.height(); }

    void begin(int width, int height, int loadedDepth) {
        try {
            targets.begin((IrisRenderingPipeline) pipeline, patch, width, height, reversed);
            for (var program : bindings.values()) {
                for (var binding : program) {
                    if (resolve(binding, 1) == null) throw new Gl41PackTargets.Unavailable("Missing Iris sampler " + binding.name);
                }
            }
            if (maskProgram != 0) seedMaskedDepth(loadedDepth);
        } catch (Gl41PackTargets.Unavailable failure) {
            if (!targetsFailed) Logger.warn("Voxy cannot bind OpenGL 4.1 pack targets. Retrying next frame.", failure);
            targetsFailed = true;
            enabled = false;
            targets.end();
            Gl41VoxyFrame.resetDepth();
            return;
        } catch (RuntimeException | LinkageError failure) {
            Logger.warn("Voxy cannot bind OpenGL 4.1 pack targets. Using terrain lighting.", failure);
            releasePrograms();
            return;
        }
        targetsFailed = false;
    }

    // Default pack behavior leaves masked pixels at far depth. With the override,
    // place them at near depth before opaque drawing, then copy them into water depth.
    private void seedMaskedDepth(int loadedDepth) {
        int oldTexture = glGetInteger(GL_TEXTURE_BINDING_2D);
        int oldSampler = glGetInteger(GL_SAMPLER_BINDING);
        int unit = glGetInteger(GL_ACTIVE_TEXTURE) - GL_TEXTURE0;
        int compare = glGetInteger(GL_DEPTH_FUNC);
        int program = glGetInteger(GL_CURRENT_PROGRAM);
        int[] outputs = new int[patch.getOpqaueTargets().length];
        for (int i = 0; i < outputs.length; i++) outputs[i] = GL_COLOR_ATTACHMENT0 + i;
        try {
            glDrawBuffer(GL_NONE);
            glDepthFunc(GL_ALWAYS);
            glUseProgram(maskProgram);
            glBindSampler(unit, 0);
            glBindTexture(GL_TEXTURE_2D, loadedDepth);
            glUniform1i(glGetUniformLocation(maskProgram, "sceneDepth"), unit);
            glUniform1f(glGetUniformLocation(maskProgram, "farDepth"), reversed ? 0 : 1);
            glDrawArrays(GL_TRIANGLES, 0, 3);
        } finally {
            glBindTexture(GL_TEXTURE_2D, oldTexture);
            glBindSampler(unit, oldSampler);
            glUseProgram(program);
            glDepthFunc(compare);
            glDrawBuffers(outputs);
        }
    }

    void beginWater() {
        targets.beginWater(patch);
    }

    // Transform each visible LOD depth back into Minecraft's clip space. The world
    // depth test protects closer surfaces. Leave all of Iris's color targets alone.
    void finish(Matrix4fc vanilla) {
        int w = targets.width(), h = targets.height();
        int texture = (int) Gl41VoxyFrame.depthView(true, w, h);
        targets.packed.draw(targets.solidDepth(), texture, reversed);
        if (depthProgram == 0) return;
        targets.end();
        int[] viewport = new int[4];
        glGetIntegerv(GL_VIEWPORT, viewport);
        if ((w != viewport[2] || h != viewport[3]) && !patch.useViewportDims()) return;
        var transform = new Matrix4f(vanilla).mul(projection.invert(new Matrix4f()));
        writeDepth(depthProgram, texture, transform, zeroToOne);
    }

    // targets.end() already restored the destination viewport, including its offset.
    static void writeDepth(int depthProgram, int texture, Matrix4fc transform, boolean zeroToOne) {
        int[] buffers = new int[glGetInteger(GL_MAX_DRAW_BUFFERS)];
        for (int i = 0; i < buffers.length; i++) buffers[i] = glGetInteger(GL_DRAW_BUFFER0 + i);
        try {
            glDrawBuffer(GL_NONE);
            glUseProgram(depthProgram);
            glActiveTexture(GL_TEXTURE0);
            glBindSampler(0, 0);
            glBindTexture(GL_TEXTURE_2D, texture);
            glUniformMatrix4fv(glGetUniformLocation(depthProgram, "transform"), false, transform.get(new float[16]));
            glUniform1i(glGetUniformLocation(depthProgram, "depthTexture"), 0);
            glUniform1i(glGetUniformLocation(depthProgram, "zeroToOne"), zeroToOne ? 1 : 0);
            glDrawArrays(GL_TRIANGLES, 0, 3);
        } finally {
            glDrawBuffers(buffers);
        }
    }

    static final String DEPTH_VERTEX = """
            #version 410 core
            out vec2 ndc;
            void main() {
                ndc = vec2(gl_VertexID == 1 ? 3.0 : -1.0, gl_VertexID == 2 ? 3.0 : -1.0);
                gl_Position = vec4(ndc, 0.0, 1.0);
            }
            """;

    private static final String MASK_FRAGMENT = """
            #version 410 core
            in vec2 ndc;
            uniform sampler2D sceneDepth;
            uniform float farDepth;
            void main() {
                if (textureLod(sceneDepth, ndc * 0.5 + 0.5, 0.0).r == farDepth) discard;
                gl_FragDepth = 1.0 - farDepth;
            }
            """;

    private static final String DEPTH_FRAGMENT = """
            #version 410 core
            in vec2 ndc;
            uniform sampler2D depthTexture;
            uniform mat4 transform;
            uniform bool zeroToOne;
            void main() {
                float z = textureLod(depthTexture, ndc * 0.5 + 0.5, 0.0).r;
                if (z == 0.0 || z == 1.0) discard;
                vec4 clip = transform * vec4(ndc, zeroToOne ? z : z * 2.0 - 1.0, 1.0);
                float nativeDepth = clip.z / clip.w;
                gl_FragDepth = clamp(zeroToOne ? nativeDepth : nativeDepth * 0.5 + 0.5, 0.0000001, 0.9999999);
            }
            """;

    void end() {
        if (targets != null) targets.end();
    }

    // Before deferred shading the pre-translucent and pre-hand copies still
    // belong to the previous frame. Share one unit for each completed snapshot.
    static String depthBinding(String name, boolean translucent) {
        return switch (name) {
            case "depthtex", "gdepthtex", "depthtex0", "depthtex1", "depthtex2" -> "vxLoadedDepth";
            case "vxDepthTexOpaque", "vxDepthTexTrans" -> translucent ? "vxDepthTexOpaque" : "vxLoadedDepth";
            default -> name;
        };
    }

    // Deduplicate by image and sampler type. Raw depth and shadow comparisons
    // need distinct units, even if their underlying OpenGL texture is the same.
    record Binding(String name, String type) {}

    static Binding binding(String name, String type, boolean translucent) {
        String target = depthBinding(name, translucent);
        return switch (target) {
            case "vxLoadedDepth", "vxDepthTexOpaque", "vxTerrainDepth" -> new Binding(target, null);
            case "vxShadow0" -> new Binding("shadowtex0", "sampler2DShadow");
            case "vxShadow1" -> new Binding("shadowtex1", "sampler2DShadow");
            case "vxShadowColor" -> new Binding("shadowcolor0", "sampler2D");
            default -> new Binding(target, type);
        };
    }

    private Gl41PackTextures.Texture resolve(Binding binding, int loadedDepth) {
        return switch (binding.name) {
            case "vxLoadedDepth" -> new Gl41PackTextures.Texture(loadedDepth, 0);
            case "vxDepthTexOpaque" -> new Gl41PackTextures.Texture(targets.solidDepth(), 0);
            case "vxTerrainDepth" -> new Gl41PackTextures.Texture(terrainDepth == 0 ? loadedDepth : terrainDepth, 0);
            default -> textures.resolve(binding.name, binding.type);
        };
    }

    int bind(boolean translucent, int loadedDepth) {
        if (!enabled || (translucent && water == 0)) return 0;
        int program = translucent ? water : opaque;
        oldProgram = glGetInteger(GL_CURRENT_PROGRAM);
        oldBuffer = glGetInteger(GL_UNIFORM_BUFFER_BINDING);
        oldIndexed = glGetIntegeri(GL_UNIFORM_BUFFER_BINDING, BLOCK);
        oldOffset = glGetInteger64i(GL_UNIFORM_BUFFER_START, BLOCK);
        oldSize = glGetInteger64i(GL_UNIFORM_BUFFER_SIZE, BLOCK);
        int active = glGetInteger(GL_ACTIVE_TEXTURE);
        bound = true;
        try {
            glUseProgram(program);
            glBindBufferBase(GL_UNIFORM_BUFFER, BLOCK, buffer);
            glUniform2f(glGetUniformLocation(program, "vxDepthExtent"), targets.width(), targets.height());
            glUniform1i(glGetUniformLocation(program, "vxReversed"), reversed ? 1 : 0);
            // The transition must stay fixed when only one shadow source is toggled.
            float range = PackUniforms.shadowRange();
            if (range <= 0) range = VoxyRenderSystem.getVanillaRenderDistance();
            if (Boolean.getBoolean("voxy.disableDistantShadows")) range = 0;
            glUniform1f(glGetUniformLocation(program, "vxShadowRange"), range);
            glUniformMatrix4fv(glGetUniformLocation(program, "vxTerrainTransform"), false, shadowTransform);
            for (var binding : bindings.get(program)) bindTexture(resolve(binding, loadedDepth));
            return program;
        } catch (RuntimeException failure) {
            unbind();
            throw failure;
        } finally {
            glActiveTexture(active);
        }
    }

    private void bindTexture(Gl41PackTextures.Texture texture) {
        int index = boundUnits++;
        int unit = FIRST_UNIT + index;
        glActiveTexture(GL_TEXTURE0 + unit);
        textureTargets[index] = texture.target();
        oldTextures[index] = glGetInteger(texture.binding());
        oldSamplers[index] = glGetInteger(GL_SAMPLER_BINDING);
        glBindTexture(texture.target(), texture.id());
        glBindSampler(unit, texture.sampler());
    }

    void unbind() {
        if (!bound) return;
        int active = glGetInteger(GL_ACTIVE_TEXTURE);
        while (boundUnits > 0) {
            int index = --boundUnits;
            glActiveTexture(GL_TEXTURE0 + FIRST_UNIT + index);
            glBindTexture(textureTargets[index], oldTextures[index]);
            glBindSampler(FIRST_UNIT + index, oldSamplers[index]);
        }
        glActiveTexture(active);
        if (oldIndexed != 0 && oldSize > 0) {
            glBindBufferRange(GL_UNIFORM_BUFFER, BLOCK, oldIndexed, oldOffset, oldSize);
        } else {
            glBindBufferBase(GL_UNIFORM_BUFFER, BLOCK, oldIndexed);
        }
        glBindBuffer(GL_UNIFORM_BUFFER, oldBuffer);
        glUseProgram(oldProgram);
        bound = false;
    }

    private void releasePrograms() {
        unbind();
        viewTargets.values().forEach(Gl41PackTargets::close);
        viewTargets.clear();
        targets = null;
        bindings.clear();
        patch = null;
        targetsFailed = false;
        if (maskProgram != 0) glDeleteProgram(maskProgram);
        maskProgram = 0;
        if (depthProgram != 0) glDeleteProgram(depthProgram);
        depthProgram = 0;
        if (opaque != 0) glDeleteProgram(opaque);
        if (water != 0) glDeleteProgram(water);
        if (buffer != 0) glDeleteBuffers(buffer);
        if (staging != null) MemoryUtil.memFree(staging);
        opaque = water = buffer = 0;
        staging = null;
        textures = null;
        uniforms = null;
        enabled = false;
    }

    private void resetPack() {
        releasePrograms();
        pipeline = null;
    }

    @Override
    public void close() {
        resetPack();
        shadows.close();
        if (terrainDepth != 0) glDeleteTextures(terrainDepth);
        terrainDepth = 0;
        uploaded = null;
    }
}
