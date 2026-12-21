package me.cortex.voxy.client.core.rendering.section.backend;

import me.cortex.voxy.common.Logger;

import me.cortex.voxy.client.core.AbstractRenderPipeline;
import me.cortex.voxy.client.core.RenderProperties;
import me.cortex.voxy.client.core.gl.shader.Shader;
import me.cortex.voxy.client.core.gl.shader.ShaderType;
import me.cortex.voxy.client.core.model.IModelStore;
import me.cortex.voxy.client.core.model.ModelQueries;
import me.cortex.voxy.client.core.model.ModelStore;
import me.cortex.voxy.client.core.rendering.Viewport;
import me.cortex.voxy.client.core.rendering.section.geometry.IGeometryData;
import me.cortex.voxy.client.core.util.IrisUtil;
import net.minecraft.client.multiplayer.ClientLevel;

import java.lang.reflect.InvocationTargetException;
import java.util.List;

//Takes in mesh ids from the hierachical traversal and may perform more culling then renders it
public abstract class AbstractSectionRenderer <T extends Viewport<T>, J extends IGeometryData> extends SectionRendererStorage {
    @FunctionalInterface
    public interface FactoryConstructor<VIEWPORT extends Viewport<VIEWPORT>, GEODATA extends IGeometryData> {
        AbstractSectionRenderer<VIEWPORT, GEODATA> create(AbstractRenderPipeline pipeline, IModelStore modelStore, GEODATA geometryData);

        default AbstractSectionRenderer<VIEWPORT, GEODATA> create(AbstractRenderPipeline pipeline, ModelStore store, GEODATA geometryData) {
            return create(pipeline, (IModelStore)store, geometryData);
        }
    }

    public record Factory<VIEWPORT extends Viewport<VIEWPORT>, GEODATA extends IGeometryData>(Class<? extends AbstractSectionRenderer<VIEWPORT, GEODATA>> clz, FactoryConstructor<VIEWPORT, GEODATA> constructor) {
        public AbstractSectionRenderer<VIEWPORT, GEODATA> create(AbstractRenderPipeline pipeline, IModelStore store, IGeometryData geometryData) {
            if (store instanceof ModelStore gl) return create(pipeline, gl, geometryData);
            return this.constructor.create(pipeline, store, (GEODATA) geometryData);
        }

        public AbstractSectionRenderer<VIEWPORT, GEODATA> create(AbstractRenderPipeline pipeline, ModelStore store, IGeometryData geometryData) {
            // 26.3 factory implementations provide only the concrete GL overload.
            return this.constructor.create(pipeline, store, (GEODATA) geometryData);
        }

        public static <VIEWPORT2 extends Viewport<VIEWPORT2>, GEODATA2 extends IGeometryData> Factory<VIEWPORT2, GEODATA2> create(Class<? extends AbstractSectionRenderer<VIEWPORT2, GEODATA2>> clz) {
            // Prefer the portable signature when a GL backend also exposes its legacy overload.
            java.lang.reflect.Constructor<?> selected = null;
            for (var candidate : clz.getConstructors()) {
                var params = candidate.getParameterTypes();
                if (params.length != 3 || params[0] != AbstractRenderPipeline.class
                        || (params[1] != IModelStore.class && params[1] != ModelStore.class)
                        || !IGeometryData.class.isAssignableFrom(params[2])) continue;
                if (selected != null) {
                    var previous = selected.getParameterTypes();
                    if (previous[2] != params[2] || previous[1] == params[1]) {
                        throw new IllegalArgumentException("Ambiguous renderer constructors in " + clz.getName());
                    }
                    if (params[1] == ModelStore.class) continue;
                }
                selected = candidate;
            }
            if (selected == null) throw new IllegalArgumentException("Missing renderer constructor in " + clz.getName());
            var constructor = selected;
            return new Factory<>(clz, (a,b,c)-> {
                try {
                    return (AbstractSectionRenderer<VIEWPORT2, GEODATA2>) constructor.newInstance(a,b,c);
                } catch (InstantiationException | IllegalAccessException | InvocationTargetException e) {
                    throw new RuntimeException(e);
                }
            });
        }
    }


    protected final J geometryManager;
    /** The GL store for legacy renderers. Non-GL subclasses use getDeviceModelStore(). */
    @org.jetbrains.annotations.Nullable
    protected final ModelStore modelStore;
    protected final RenderProperties properties;
    protected AbstractSectionRenderer(RenderProperties properties, ModelStore store, J geometryManager) {
        this(properties, (IModelStore)store, geometryManager);
    }

    protected AbstractSectionRenderer(RenderProperties properties, IModelStore modelStore, J geometryManager) {
        super(modelStore);
        this.properties = properties;
        this.geometryManager = geometryManager;
        this.modelStore = modelStore instanceof ModelStore gl ? gl : null;
    }

    protected final IModelStore getDeviceModelStore() {
        return super.modelStore;
    }

    public abstract void renderOpaque(T viewport);
    public abstract void buildDrawCalls(T viewport);
    public abstract void renderTemporal(T viewport);
    public void postOpaquePreperation(T viewport){}//can be used for next frame culling
    public abstract void renderTranslucent(T viewport);
    public abstract T createViewport();
    public abstract void free();

    public J getGeometryManager() {
        return this.geometryManager;
    }

    public void addDebug(List<String> lines) {}

    protected static void addDirectionalFaceTint(Shader.Builder<?> builder, ClientLevel cl) {
        var cardinalLight = cl.cardinalLighting();
        builder.define("NO_SHADE_FACE_TINT", cardinalLight.up());
        builder.define("UP_FACE_TINT", cardinalLight.up());
        builder.define("DOWN_FACE_TINT", cardinalLight.down());
        builder.define("Z_AXIS_FACE_TINT", cardinalLight.north());//assumed here that Direction.SOUTH returns the same value
        builder.define("X_AXIS_FACE_TINT", cardinalLight.east());//assumed here that Direction.WEST returns the same value
        //Only smooth lighting darkens a face by the block in front; changing that option rebuilds this renderer
        // (MixinLevelExtractor). See computeAdjacentBlockShade in lod/quad_util.glsl
        float level = IrisUtil.ambientOcclusionLevel();
        if (net.minecraft.client.Minecraft.getInstance().options.ambientOcclusion().get() && level > 0) {
            float shade = ModelQueries.SHADE_BRIGHTNESS_OF_FULL_BLOCK;
            builder.define("ADJACENT_BLOCK_SHADE", shade + (1 - level) * (1 - shade));
        }
        builder.defineIf("VOXY_SEPARATE_AO", IrisUtil.useSeparateAmbientOcclusion());
        /*
        //TODO: generate the tinting table here and use the replacement feature
        float[] tints = new float[7];
        tints[6] = cl.getShade(Direction.UP, false);
        for (Direction direction : Direction.values()) {
            tints[direction.get3DDataValue()] = cl.getShade(direction, true);
        }*/
    }

    protected static Shader tryCompilePatchedOrNormal(Shader.Builder<?> builder, String shader, String original) {
        boolean patched = shader != original;//This is the correct comparison type (reference)
        try {
            return builder.clone()
                    .defineIf("PATCHED_SHADER", patched)
                    .addSource(ShaderType.FRAGMENT, shader)
                    .compile();
        } catch (RuntimeException e) {
            if (patched) {
                Logger.error("Failed to compile shader patch, using normal pipeline to prevent errors", e);
                return tryCompilePatchedOrNormal(builder, original, original);
            } else {
                throw e;
            }
        }
    }
}

// Fields lack covariant bridges. A getfield compiled for the port's IModelStore
// descriptor resolves here, while the original GL descriptor resolves on the subclass.
abstract class SectionRendererStorage {
    protected final IModelStore modelStore;

    SectionRendererStorage(IModelStore modelStore) {
        this.modelStore = modelStore;
    }
}
