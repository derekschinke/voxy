package me.cortex.voxy.client.iris;

import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.VoxyRenderSystem;
import me.cortex.voxy.client.core.vk.render.VkViewport;
import me.cortex.voxy.client.iris.IrisVoxyRenderPipelineData.StructLayout;
import me.cortex.voxy.client.iris.IrisVoxyRenderPipelineData.UniformWritingHolder;
import net.irisshaders.iris.gl.uniform.UniformType;
import net.irisshaders.iris.helpers.MatrixUtils;
import net.irisshaders.iris.pipeline.transform.ShaderResourceLayout;
import net.irisshaders.iris.shadows.ShadowRenderer;
import net.irisshaders.iris.uniforms.buffer.BufferUniformHolder;
import net.irisshaders.iris.uniforms.custom.CustomUniforms;
import net.irisshaders.iris.uniforms.custom.cached.CachedUniform;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector4f;
import org.lwjgl.system.MemoryUtil;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongConsumer;

/** One std140 block per pack pipeline. Update it on the render thread before each draw. */
public final class PackUniforms {
    private final StructLayout block;
    private final Matrix4f projection = new Matrix4f();
    private final Matrix4f modelView = new Matrix4f();
    private final Matrix4f viewProjection = new Matrix4f();
    private final Matrix4f previousProjection = new Matrix4f();
    private final Matrix4f previousModelView = new Matrix4f();
    private final Matrix4f previousViewProjection = new Matrix4f();
    private final Matrix4f shadowProjection = new Matrix4f();
    private final Matrix4f shadowModelView = new Matrix4f();
    private final Matrix4f inverse = new Matrix4f();
    private final Vector4f depthRow = new Vector4f();
    private final Vector4f wRow = new Vector4f();
    private VkViewport viewport;
    private int frame;
    private float nearPlane;
    private float farPlane;
    private boolean glInitialized;

    /** Register pack-only dependencies before Iris removes unused frame uniforms. */
    public static void retain(CustomUniforms uniforms, IrisShaderPatch patch) {
        var requested = Set.copyOf(List.of(patch.getUniformList()));
        // Iris records the names reported by bindCachedUniform. Voxy writes its own buffer.
        try (var holder = new BufferUniformHolder(new ShaderResourceLayout(16, Map.of(), List.of())) {
            @Override
            public boolean bindCachedUniform(CachedUniform uniform) {
                return requested.contains(uniform.getName());
            }
        }) {
            uniforms.assignTo(holder);
        }
    }

    public PackUniforms(CustomUniforms uniforms, IrisShaderPatch patch) {
        var requested = new LinkedHashSet<>(List.of(patch.getUniformList()));
        var dynamic = new ArrayList<UniformWritingHolder>();
        for (String name : requested) {
            switch (name) {
                case "vxRenderDistance" -> dynamic.add(writer(name, UniformType.INT,
                        ptr -> MemoryUtil.memPutInt(ptr, Math.round(VoxyConfig.CONFIG.sectionRenderDistance * 32))));
                case "vxNearPlane" -> dynamic.add(writer(name, UniformType.FLOAT,
                        ptr -> MemoryUtil.memPutFloat(ptr, nearPlane)));
                case "vxFarPlane" -> dynamic.add(writer(name, UniformType.FLOAT,
                        ptr -> MemoryUtil.memPutFloat(ptr, farPlane)));
                default -> {
                    Matrix4f matrix = switch (name) {
                        case "vxProj", "vxProjInv" -> projection;
                        case "vxModelView", "vxModelViewInv" -> modelView;
                        case "vxViewProj", "vxViewProjInv" -> viewProjection;
                        case "vxProjPrev" -> previousProjection;
                        case "vxModelViewPrev" -> previousModelView;
                        case "vxViewProjPrev" -> previousViewProjection;
                        case "shadowModelViewInverse" -> shadowModelView;
                        case "shadowProjectionInverse" -> shadowProjection;
                        default -> null;
                    };
                    if (matrix != null) {
                        boolean invert = name.endsWith("Inv") || name.endsWith("Inverse");
                        dynamic.add(writer(name, UniformType.MAT4,
                                ptr -> (invert ? matrix.invert(inverse) : matrix).getToAddress(ptr)));
                    }
                }
            }
        }
        dynamic.add(writer("shadowProjection", UniformType.MAT4, shadowProjection::getToAddress));
        dynamic.add(writer("shadowModelView", UniformType.MAT4, shadowModelView::getToAddress));
        dynamic.add(writer("voxyShadowRange", UniformType.FLOAT, ptr -> MemoryUtil.memPutFloat(ptr,
                Boolean.getBoolean("voxy.disableShadowMaps") ? 0 : shadowRange())));
        var members = IrisVoxyRenderPipelineData.createUniformSet(uniforms, patch, dynamic);
        block = IrisVoxyRenderPipelineData.createUniformLayoutStructAndUpdater(members);
    }

    public static float shadowRange() {
        var projection = ShadowRenderer.PROJECTION;
        if (projection == null || projection.m33() != 1.0f) return 0;
        float extent = Math.min(Math.abs(1.0f / projection.m00()), ShadowRenderer.renderDistance * 16.0f);
        return Math.min(extent, VoxyRenderSystem.getVanillaRenderDistance());
    }

    private static UniformWritingHolder writer(String name, UniformType type, LongConsumer write) {
        return new UniformWritingHolder(name, type, offset -> address -> write.accept(address + offset));
    }

    public String layout() {
        return block.layout();
    }

    public int size() {
        return (block.size() + 15) & ~15;
    }

    /** The destination must have at least size() writable bytes. */
    public void update(long address, VkViewport viewport) {
        boolean firstFrame = this.viewport != viewport;
        if (!firstFrame && frame != viewport.frameId) savePrevious();
        this.viewport = viewport;
        frame = viewport.frameId;
        nearPlane = viewport.nearPlane;
        farPlane = viewport.farPlane;
        projection.set(viewport.projection);
        // Pack shaders reconstruct clip depth as 2 * (1 - gl_FragCoord.z) - 1.
        projection.setRow(2, projection.getRow(2, depthRow).mul(-2).add(projection.getRow(3, wRow)));
        write(address, viewport.modelView, firstFrame);
    }

    /** Call once per frame. OpenGL 4.1 clip depth spans minus one to one. */
    public void updateGl41(long address, Matrix4fc projection, Matrix4fc modelView, boolean reversed) {
        if (glInitialized) savePrevious();
        this.projection.set(projection);
        if (reversed) this.projection.setRow(2, projection.getRow(2, depthRow).negate());
        nearPlane = this.projection.perspectiveNear();
        farPlane = this.projection.perspectiveFar();
        write(address, modelView, !glInitialized);
        glInitialized = true;
    }

    private void write(long address, Matrix4fc view, boolean firstFrame) {
        modelView.set(view);
        projection.mul(modelView, viewProjection);
        if (firstFrame) savePrevious();

        if (ShadowRenderer.PROJECTION != null && ShadowRenderer.MODELVIEW != null) {
            shadowProjection.set(MatrixUtils.toMinusOneToOne(ShadowRenderer.PROJECTION));
            shadowModelView.set(ShadowRenderer.MODELVIEW);
        } else {
            shadowProjection.identity();
            shadowModelView.identity();
        }
        block.updater().accept(address);
    }

    private void savePrevious() {
        previousProjection.set(projection);
        previousModelView.set(modelView);
        previousViewProjection.set(viewProjection);
    }
}
