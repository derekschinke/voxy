package me.cortex.voxy.client.core;

import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.client.iris.IGetVoxyPatchData;
import me.cortex.voxy.client.iris.PackUniforms;
import me.cortex.voxy.client.mixin.iris.IrisRenderingPipelineAccessor;
import com.mojang.renderpearl.backend.opengl.GlTextureView;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.world.WorldEngine;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import net.caffeinemc.mods.sodium.client.render.viewport.CameraTransform;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;

import static org.lwjgl.opengl.GL41C.*;

/** Pack programs and bindings for the OpenGL 4.1 terrain renderer. */
final class Gl41PackLighting implements AutoCloseable {
    // The renderer reserves texture units 0 and 1 for the lightmap and block atlas.
    private static final int BLOCK = 3;
    private static final int FIRST_UNIT = 2;
    private static final String[] SAMPLERS = {
            "noisetex", "vxShadow0", "vxShadow1", "vxShadowColor", "vxTerrainDepth",
            "vxDepthTexOpaque", "gaux4", "colortex19", "gaux2"
    };
    private final int[] oldTextures = new int[SAMPLERS.length];
    private final int[] oldSamplers = new int[SAMPLERS.length];
    private int oldBuffer, oldIndexed, oldProgram, boundUnits;
    private long oldOffset, oldSize;
    private boolean bound, reversed, enabled;
    private int opaque, water, buffer;
    private ByteBuffer staging;
    private Object pipeline;
    private Gl41PackTextures textures;
    private PackUniforms uniforms;
    final TerrainShadowMap shadows;
    private final float[] shadowTransform = new float[16];
    private TerrainShadowMap.Frame uploaded;
    private int terrainDepth;
    private boolean loggedAttachments;
    private int attachedMaterial;

    Gl41PackLighting(WorldEngine world) {
        shadows = new TerrainShadowMap(world);
    }

    void refresh(ChunkRenderMatrices matrices, CameraTransform camera) {
        enabled = false;
        if (Boolean.getBoolean("voxy.disablePackLighting") || !IrisUtil.IRIS_INSTALLED) return;
        try {
            if (IrisUtil.irisShadowActive()) return;
            if (!IrisUtil.irisPipelineActive()) {
                resetPack();
                return;
            }
            refreshPack(matrices, camera);
        } catch (RuntimeException | LinkageError | ReflectiveOperationException failure) {
            Logger.warn("Voxy could not load OpenGL 4.1 pack lighting. Using terrain lighting.", failure);
            releasePrograms();
        }
    }

    private void refreshPack(ChunkRenderMatrices matrices, CameraTransform camera) throws ReflectiveOperationException {
        var current = Iris.getPipelineManager().getPipelineNullable();
        if (!(current instanceof IrisRenderingPipeline iris) || !(current instanceof IGetVoxyPatchData data)
                || data.voxy$getPatchData() == null) {
            resetPack();
            return;
        }
        // Retry a failed program only when Iris has replaced its pipeline.
        if (pipeline == current && opaque == 0) return;
        boolean changed = current != pipeline;
        pipeline = current;
        var frame = Gl41PackTextures.read(iris);
        if (changed || textures == null || textures.hasShadows() != frame.hasShadows()
                || (textures.water() == null) != (frame.water() == null)) {
            releasePrograms();
            var patch = data.voxy$getPatchData();
            if (frame.noise() == null || !patch.getPatchOpaqueSource().contains("gbufferData6")) return;
            uniforms = new PackUniforms(data.voxy$getCustomUniforms(), patch);
            loggedAttachments = false;
            opaque = compile(patch.getPatchOpaqueSource(), false, frame.hasShadows(), patch.getTAAShift());
            if (frame.water() != null && patch.getPatchTranslucentSource() != null) {
                try {
                    water = compile(patch.getPatchTranslucentSource(), true, frame.hasShadows(), patch.getTAAShift());
                } catch (RuntimeException failure) {
                    Logger.warn("Voxy could not compile the OpenGL 4.1 water shader. Using terrain lighting for water.", failure);
                }
            }
            staging = MemoryUtil.memAlloc(uniforms.size());
            buffer = glGenBuffers();
            Logger.info("Voxy OpenGL 4.1 uses Iris pack lighting, shadow maps=" + frame.hasShadows()
                    + ", water=" + (water != 0));
        }
        textures = frame;
        if (frame.noise() == null) return;
        var shadowFrame = shadows.update(camera.x, camera.y, camera.z);
        if (shadowFrame != null && shadowFrame != uploaded) {
            uploadTerrainDepth(shadowFrame.depth());
            uploaded = shadowFrame;
        }
        shadows.transform(camera.x, camera.y, camera.z).get(shadowTransform);
        int compare = glGetInteger(GL_DEPTH_FUNC);
        reversed = compare == GL_GEQUAL || compare == GL_GREATER;
        uniforms.updateGl41(MemoryUtil.memAddress(staging), matrices.projection(), matrices.modelView(), reversed);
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
        String shift = jitter == null || jitter.isBlank() ? null
                : "layout(std140) uniform PackUniforms " + uniforms.layout() + ";\nvec2 vxShift() " + jitter + "\n";
        int program = Gl41TerrainRenderer.createProgram(Gl41PackShader.fragment(source, uniforms.layout(), translucent, shadows), shift);
        int index = glGetUniformBlockIndex(program, "PackUniforms");
        if (index == GL_INVALID_INDEX || glGetActiveUniformBlocki(program, index, GL_UNIFORM_BLOCK_DATA_SIZE) > uniforms.size()) {
            glDeleteProgram(program);
            throw new IllegalStateException("OpenGL pack uniform layout does not fit the Voxy buffer");
        }
        glUniformBlockBinding(program, index, BLOCK);
        for (int i = 0; i < SAMPLERS.length; i++) {
            glProgramUniform1i(program, glGetUniformLocation(program, SAMPLERS[i]), FIRST_UNIT + i);
        }
        return program;
    }

    boolean active() {
        return enabled;
    }

    // Iris can reorder, replace or omit attachments when the pack or viewport changes.
    // Only write material data to a texture verified to be colortex6.
    int materialBuffer(int[] buffers) {
        if (!enabled || buffers[0] == GL_NONE || !(pipeline instanceof IrisRenderingPipeline iris)) return GL_NONE;
        var targets = ((IrisRenderingPipelineAccessor) iris).getRenderTargets();
        var target = targets.get(6);
        var color = targets.get(0);
        int first = glGetFramebufferAttachmentParameteri(GL_DRAW_FRAMEBUFFER, buffers[0], GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME);
        int result = GL_NONE;
        int free = GL_NONE;
        if (target != null) {
            // Disabled draw buffers can still have textures attached.
            int limit = GL_COLOR_ATTACHMENT0 + glGetInteger(GL_MAX_COLOR_ATTACHMENTS);
            for (int attachment = GL_COLOR_ATTACHMENT0; attachment < limit; attachment++) {
                if (attachment == buffers[0]) continue;
                int type = glGetFramebufferAttachmentParameteri(GL_DRAW_FRAMEBUFFER, attachment, GL_FRAMEBUFFER_ATTACHMENT_OBJECT_TYPE);
                if (type == GL_NONE && free == GL_NONE) free = attachment;
                if (type != GL_TEXTURE) continue;
                int texture = glGetFramebufferAttachmentParameteri(GL_DRAW_FRAMEBUFFER,
                        attachment, GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME);
                if (target.getTextureView(false, false) instanceof GlTextureView main && main.glId() == texture
                        || target.getTextureView(true, false) instanceof GlTextureView alt && alt.glId() == texture) {
                    result = attachment;
                    break;
                }
            }
        }
        // Some Iris versions bind only the color target during Sodium's cutout pass.
        // Borrow an empty slot for this draw and return it before the water pass.
        if (result == GL_NONE && target != null && color != null && free != GL_NONE
                && color.getWidth() == target.getWidth() && color.getHeight() == target.getHeight()
                && color.getTextureView(false, false) instanceof GlTextureView main
                && color.getTextureView(true, false) instanceof GlTextureView alt
                && (main.glId() == first || alt.glId() == first)
                && target.getTextureView(iris.getFlippedAfterPrepare().contains(6), false) instanceof GlTextureView properties
                && !properties.isClosed()) {
            glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, free, GL_TEXTURE_2D, properties.glId(), 0);
            attachedMaterial = free;
            if (glCheckFramebufferStatus(GL_DRAW_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE) result = free;
            else detachMaterial();
        }
        if (!loggedAttachments && Boolean.getBoolean("voxy.debug")) {
            Logger.info("Voxy OpenGL material attachment=" + result + " borrowed=" + attachedMaterial);
            loggedAttachments = true;
        }
        return result;
    }

    void detachMaterial() {
        if (attachedMaterial != GL_NONE) {
            glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, attachedMaterial, GL_TEXTURE_2D, 0, 0);
            attachedMaterial = GL_NONE;
        }
    }

    /** Returns zero if the renderer should use its own program for this pass. */
    int bind(boolean translucent, int opaqueColor, int opaqueDepth) {
        if (!enabled || (translucent && (water == 0 || opaqueColor == 0 || opaqueDepth == 0))) return 0;
        Gl41PackTextures.Texture gaux2 = null;
        if (translucent && glGetUniformLocation(water, "gaux2") >= 0) {
            gaux2 = Gl41PackTextures.gaux2((IrisRenderingPipeline) pipeline);
            if (gaux2 == null) return 0;
        }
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
            glUniform1i(glGetUniformLocation(program, "vxReversed"), reversed ? 1 : 0);
            // The transition must stay fixed when only one shadow source is toggled.
            float range = PackUniforms.shadowRange();
            if (range <= 0) range = VoxyRenderSystem.getVanillaRenderDistance();
            if (Boolean.getBoolean("voxy.disableDistantShadows")) range = 0;
            glUniform1f(glGetUniformLocation(program, "vxShadowRange"), range);
            glUniformMatrix4fv(glGetUniformLocation(program, "vxTerrainTransform"), false, shadowTransform);
            bindTexture(textures.noise());
            bindTexture(textures.depth0());
            bindTexture(textures.depth1());
            bindTexture(textures.shadowColor());
            // The driver validates active samplers even while the zero transform skips terrain shadows.
            // Pack lighting always has a noise texture. Borrow it until the first shadow atlas arrives.
            bindTexture(terrainDepth == 0 ? textures.noise() : new Gl41PackTextures.Texture(terrainDepth, 0));
            if (translucent) {
                bindTexture(new Gl41PackTextures.Texture(opaqueDepth, 0));
                bindTexture(textures.water());
                bindTexture(new Gl41PackTextures.Texture(opaqueColor, 0));
                if (gaux2 != null) bindTexture(gaux2);
            }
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
        oldTextures[index] = glGetInteger(GL_TEXTURE_BINDING_2D);
        oldSamplers[index] = glGetInteger(GL_SAMPLER_BINDING);
        glBindTexture(GL_TEXTURE_2D, texture == null ? 0 : texture.id());
        glBindSampler(unit, texture == null ? 0 : texture.sampler());
    }

    void unbind() {
        if (!bound) return;
        int active = glGetInteger(GL_ACTIVE_TEXTURE);
        while (boundUnits > 0) {
            int index = --boundUnits;
            glActiveTexture(GL_TEXTURE0 + FIRST_UNIT + index);
            glBindTexture(GL_TEXTURE_2D, oldTextures[index]);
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
