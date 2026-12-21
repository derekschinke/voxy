package me.cortex.voxy.client.iris;

import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.mixin.iris.CustomUniformsAccessor;
import me.cortex.voxy.client.core.VoxyRenderSystem;
import me.cortex.voxy.client.core.Gl41VoxyFrame;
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
import java.util.regex.Pattern;

/** One std140 block per pack pipeline. Update it on the render thread before each draw. */
public final class PackUniforms {
    public static final Pattern UNIFORM = Pattern.compile("\\buniform\\s+(?:(?:highp|mediump|lowp)\\s+)?(\\w+)\\s+(\\w+)\\s*;");
    private static final Pattern GROUP = Pattern.compile(
            "\\buniform\\s+((?:(?:lowp|mediump|highp)\\s+)?\\w+)\\s+(\\w+(?:\\s*,\\s*\\w+)+)\\s*;");

    // Uniform discovery, sampler binding and GLSL rewriting must see the same names.
    static String splitDeclarations(String source) {
        if (source == null) return null;
        return GROUP.matcher(source).replaceAll(match -> {
            var declarations = new StringBuilder();
            for (String name : match.group(2).split("\\s*,\\s*")) {
                declarations.append("uniform ").append(match.group(1)).append(' ').append(name).append(';');
            }
            return declarations.toString();
        });
    }

    private static final Pattern COMMENTS = Pattern.compile("//[^\\n]*|/\\*[\\s\\S]*?\\*/");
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
    private record History(Matrix4f projection, Matrix4f view, Matrix4f combined) {
        History() { this(new Matrix4f(), new Matrix4f(), new Matrix4f()); }
    }
    private final java.util.IdentityHashMap<Object, History> glHistory = new java.util.IdentityHashMap<>();

    // Includes can declare uniforms that the pack did not repeat in voxy.json.
    private static Set<String> requestedUniforms(IrisShaderPatch patch) {
        var names = new LinkedHashSet<>(List.of(patch.getUniformList()));
        addDeclarations(names, patch.getPatchOpaqueSource());
        addDeclarations(names, patch.getPatchTranslucentSource());
        addDeclarations(names, patch.getTAAShift());
        return names;
    }

    private static void addDeclarations(Set<String> names, String source) {
        if (source == null) return;
        var declarations = UNIFORM.matcher(COMMENTS.matcher(source).replaceAll(" "));
        while (declarations.find()) {
            if (!declarations.group(1).contains("sampler")) names.add(declarations.group(2));
        }
    }

    /** Discover only live declarations. A commented example must not change a sampler's type or binding. */
    public static String discoverSamplers(Map<String, String> requested, String source) {
        String code = COMMENTS.matcher(source).replaceAll(" ");
        var declarations = UNIFORM.matcher(code);
        while (declarations.find()) {
            if (declarations.group(1).contains("sampler")) {
                requested.putIfAbsent(declarations.group(2), declarations.group(1));
            }
        }
        return code;
    }

    /** The renderer emits its own sampler declarations and one shared block for both terrain passes. */
    public static String removeDeclarations(String source, String layout) {
        return UNIFORM.matcher(source).replaceAll(match ->
                match.group(1).contains("sampler") || layout.contains(" " + match.group(2) + ";")
                        ? "" : match.group());
    }

    /** Register pack-only dependencies before Iris removes unused frame uniforms. */
    public static void retain(CustomUniforms uniforms, IrisShaderPatch patch) {
        var locations = retainLocations(uniforms, patch);
        ((CustomUniformsAccessor) uniforms).getLocationMap().put(patch, locations);
    }

    static Object2IntMap<CachedUniform> retainLocations(CustomUniforms uniforms, IrisShaderPatch patch) {
        var requested = requestedUniforms(patch);
        var declared = List.of(patch.getUniformList());
        var locations = new Object2IntOpenHashMap<CachedUniform>();
        // Iris records the names reported by bindCachedUniform. Voxy writes its own buffer.
        try (var holder = new BufferUniformHolder(new ShaderResourceLayout(16, Map.of(), List.of())) {
            @Override
            public boolean bindCachedUniform(CachedUniform uniform) {
                if (!requested.contains(uniform.getName())) return false;
                // The original location was the first index in voxy.json. Includes may add
                // retained uniforms without a declared index. Never invent one for them.
                int index = declared.indexOf(uniform.getName());
                if (index >= 0) locations.put(uniform, index);
                return true;
            }
        }) {
            uniforms.assignTo(holder);
        }
        return locations;
    }

    public PackUniforms(CustomUniforms uniforms, IrisShaderPatch patch) {
        var requested = requestedUniforms(patch);
        var dynamic = new ArrayList<UniformWritingHolder>();
        for (String name : requested) {
            switch (name) {
                case "vxRenderDistance" -> dynamic.add(writer(name, UniformType.INT,
                        ptr -> MemoryUtil.memPutInt(ptr, Math.round(VoxyConfig.CONFIG.renderSections() * 32))));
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
        var members = IrisVoxyRenderPipelineData.createUniformSet(uniforms, requested, dynamic);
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

    /** Call once per frame with the same forward projection Iris receives. */
    public void updateGl41(long address, Matrix4fc forwardProjection, Matrix4fc modelView) {
        Object eye = Gl41VoxyFrame.currentEye();
        History history = glHistory.get(eye);
        if (history != null) {
            previousProjection.set(history.projection);
            previousModelView.set(history.view);
            previousViewProjection.set(history.combined);
        }
        this.projection.set(forwardProjection);
        // Match the planes used to build this projection. Reconstructing a distant
        // far plane from the rounded float matrix loses precision.
        nearPlane = Gl41VoxyFrame.nearPlane();
        farPlane = Gl41VoxyFrame.farPlane();
        write(address, modelView, history == null);
        if (history == null) glHistory.put(eye, history = new History());
        history.projection.set(projection);
        history.view.set(modelView);
        history.combined.set(viewProjection);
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
