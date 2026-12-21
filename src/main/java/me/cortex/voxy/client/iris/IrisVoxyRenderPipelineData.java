package me.cortex.voxy.client.iris;

import com.google.common.collect.ImmutableSet;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.opengl.GlTextureView;
import it.unimi.dsi.fastutil.ints.Int2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectFunction;
import kroppeb.stareval.function.FunctionReturn;
import kroppeb.stareval.function.Type;
import me.cortex.voxy.client.core.IrisVoxyRenderPipeline;
import me.cortex.voxy.client.core.gl.GlState;
import me.cortex.voxy.client.core.rendering.util.LightMapHelper;
import me.cortex.voxy.client.mixin.iris.IrisRenderingPipelineAccessor;
import me.cortex.voxy.common.Logger;
import net.irisshaders.iris.backend.IrisImage;
import net.irisshaders.iris.gl.buffer.ShaderStorageBufferHolder;
import net.irisshaders.iris.gl.image.ImageHolder;
import net.irisshaders.iris.gl.sampler.GlSampler;
import net.irisshaders.iris.gl.sampler.SamplerHolder;
import net.irisshaders.iris.gl.sampler.SamplerHolder.TextureBinding;
import net.irisshaders.iris.gl.texture.InternalTextureFormat;
import net.irisshaders.iris.gl.uniform.*;
import net.irisshaders.iris.layer.GbufferPrograms;
import net.irisshaders.iris.pbr.TextureTracker;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.targets.RenderTarget;
import net.irisshaders.iris.targets.RenderTargets;
import net.irisshaders.iris.targets.WorldRenderTargets;
import net.irisshaders.iris.uniforms.CapturedRenderingState;
import net.irisshaders.iris.uniforms.custom.CustomUniforms;
import net.irisshaders.iris.uniforms.custom.cached.*;
import org.joml.*;
import org.lwjgl.system.MemoryUtil;

import java.util.*;
import java.util.function.IntConsumer;
import java.util.function.IntSupplier;
import java.util.function.LongConsumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static org.lwjgl.opengl.ARBDirectStateAccess.glBindTextureUnit;
import static org.lwjgl.opengl.ARBUniformBufferObject.glBindBufferBase;
import static org.lwjgl.opengl.GL11C.glGetInteger;
import static org.lwjgl.opengl.GL13C.GL_ACTIVE_TEXTURE;
import static org.lwjgl.opengl.GL13C.GL_TEXTURE0;
import static org.lwjgl.opengl.GL33C.glBindSampler;
import static org.lwjgl.opengl.GL43C.GL_SHADER_STORAGE_BUFFER;

public class IrisVoxyRenderPipelineData extends IrisDrawTargetSuppliers {
    public IrisVoxyRenderPipeline thePipeline;
    // Keep the original arrays live even for callers that cache their references.
    public final int[] opaqueDrawTargets;
    public final int[] translucentDrawTargets;
    private final String opaquePatch;
    private final String translucentPatch;
    private final StructLayout uniforms;
    private final Runnable blendingSetup;
    private final ImageSet imageSet;
    private final SSBOSet ssboSet;
    public final boolean renderToVanillaDepth;
    public final float[] resolutionScale;
    public final String TAA;
    public final boolean useViewportDims;
    public final boolean deferTranslucency;
    public final boolean skipShaderDepthHackFix;
    public final boolean useDynamicFarPlane;

    IrisVoxyRenderPipelineData(IrisShaderPatch patch, IntSupplier[] opaqueDrawTargets, IntSupplier[] translucentDrawTargets, StructLayout uniformSet, Runnable blendingSetup, ImageSet imageSet, SSBOSet ssboSet) {
        super(opaqueDrawTargets, translucentDrawTargets);
        this.opaqueDrawTargets = new int[opaqueDrawTargets.length];
        this.translucentDrawTargets = new int[translucentDrawTargets.length];
        refreshDrawTargets();
        this.opaquePatch = patch.getPatchOpaqueSource();
        this.translucentPatch = patch.getPatchTranslucentSource();
        this.uniforms = uniformSet;
        this.blendingSetup = blendingSetup;
        this.imageSet = imageSet;
        this.ssboSet = ssboSet;
        this.renderToVanillaDepth = patch.emitToVanillaDepth();
        this.TAA = patch.getTAAShift();
        this.resolutionScale = patch.getRenderScale();
        this.useViewportDims = patch.useViewportDims();
        this.deferTranslucency = patch.deferedTranslucentRendering();
        this.skipShaderDepthHackFix = patch.skipShaderDepthHackFix();
        this.useDynamicFarPlane = patch.useDynamicFarPlane();
    }

    /** Iris 1.12 replaces textures on resize. Resolve both sets before attaching either one. */
    public final void refreshDrawTargets() {
        try {
            for (int i = 0; i < opaqueDrawTargets.length; i++) {
                opaqueDrawTargets[i] = super.opaqueDrawTargets[i].getAsInt();
            }
            for (int i = 0; i < translucentDrawTargets.length; i++) {
                translucentDrawTargets[i] = super.translucentDrawTargets[i].getAsInt();
            }
        } catch (RuntimeException | Error failure) {
            clearDrawTargets();
            throw failure;
        }
    }

    public final void clearDrawTargets() {
        Arrays.fill(opaqueDrawTargets, 0);
        Arrays.fill(translucentDrawTargets, 0);
    }

    public SSBOSet getSsboSet() {
        return this.ssboSet;
    }

    public ImageSet getImageSet() {
        return this.imageSet;
    }

    public StructLayout getUniforms() {
        return this.uniforms;
    }
    public Runnable getBlender() {
        return this.blendingSetup;
    }
    public String opaqueFragPatch() {
        return this.opaquePatch;
    }
    public String translucentFragPatch() {
        return this.translucentPatch;
    }


    public static IrisVoxyRenderPipelineData buildPipeline(IrisRenderingPipeline ipipe, IrisShaderPatch patch, CustomUniforms cu, ShaderStorageBufferHolder ssboHolder) {
        var uniforms = createUniformLayoutStructAndUpdater(createUniformSet(cu, patch));


        var imageSet = createImageSet(ipipe, patch);

        var ssboSet = createSSBOLayouts(patch.getSSBOs(), ssboHolder);

        var opaqueDrawTargets = getDrawBuffers(patch.getOpqaueTargets(), ipipe.getFlippedAfterPrepare(), ((IrisRenderingPipelineAccessor)ipipe).getRenderTargets());
        var translucentDrawTargets = getDrawBuffers(patch.getTranslucentTargets(), ipipe.getFlippedAfterPrepare(), ((IrisRenderingPipelineAccessor)ipipe).getRenderTargets());



        //TODO: need to transform the string patch with the uniform decleration aswell as sampler declerations
        return new IrisVoxyRenderPipelineData(patch, opaqueDrawTargets, translucentDrawTargets, uniforms, patch.createBlendSetup(), imageSet, ssboSet);
    }

    private static IntSupplier[] getDrawBuffers(int[] targets, ImmutableSet<Integer> stageWritesToAlt, RenderTargets rt) {
        IntSupplier[] targetTextures = new IntSupplier[targets.length];
        for(int i = 0; i < targets.length; i++) {
            RenderTarget target = rt.getOrCreate(targets[i]);
            boolean writesToAlt = stageWritesToAlt.contains(targets[i]);
            //Iris 1.12 removed the GL texture name getters, so read the name from the base (non mipmapped) texture view.
            // The view is read on each call, because Iris swaps in a new texture on a resize and deletes the old one
            targetTextures[i] = () -> ((GlTextureView) target.getTextureView(writesToAlt, false)).glId();
        }
        return targetTextures;
    }


    private static String convertToGlslType(UniformType type) {
        return switch (type) {
            case INT -> "int";
            case FLOAT -> "float";
            case MAT3 -> "mat3";
            case MAT4 -> "mat4";
            case VEC2 -> "vec2";
            case VEC2I -> "ivec2";
            case VEC3 -> "vec3";
            case VEC3I -> "ivec3";
            case VEC4 -> "vec4";
            case VEC4I -> "ivec4";
        };
    }

    public boolean shouldDeferTranslucency() {
        return false;
    }

    public record StructLayout(int size, String layout, LongConsumer updater) {}
    static StructLayout createUniformLayoutStructAndUpdater(List<UniformWritingHolder> uniforms) {
        if (uniforms.size() == 0) {
            return null;
        }

        List<UniformWritingHolder>[] ordering = new List[]{new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), new ArrayList<>()};

        //Creates an optimial struct layout for the uniforms
        for (var uniform : uniforms) {
            int order = getUniformOrdering(uniform.type);
            ordering[order].add(uniform);
        }

        //Emit the ordering, note this is not optimial, but good enough, e.g. if have even number of align 2, emit that after align 4
        int pos = 0;
        Int2ObjectLinkedOpenHashMap<UniformWritingHolder> layout = new Int2ObjectLinkedOpenHashMap<>();
        for (var uniform : ordering[0]) {//Emit exact align 4
            layout.put(pos, uniform); pos += getSizeAndAlignment(uniform.type)>>5;
        }
        if (!ordering[1].isEmpty() && (ordering[1].size()&1)==0) {
            //Emit all the align 2 as there is an even number of them
            for (var uniform : ordering[1]) {
                layout.put(pos, uniform); pos += getSizeAndAlignment(uniform.type)>>5;
            }
            ordering[1].clear();
        }
        //Emit align 3
        for (var uniform : ordering[2]) {//Emit size odd, alignment must be 4
            layout.put(pos, uniform); pos += getSizeAndAlignment(uniform.type)>>5;
            //We must get a size 1 to pad to align 4
            if (!ordering[3].isEmpty()) {//Size 1
                uniform = ordering[3].removeFirst();
                layout.put(pos, uniform); pos += getSizeAndAlignment(uniform.type)>>5;
            } else {//Padding must be injected
                pos += 1;
            }
        }

        //Emit align 2
        for (var uniform : ordering[1]) {
            layout.put(pos, uniform); pos += getSizeAndAlignment(uniform.type)>>5;
        }

        //Emit align 1
        for (var uniform : ordering[3]) {
            layout.put(pos, uniform); pos += getSizeAndAlignment(uniform.type)>>5;
        }

        if (layout.size()!=uniforms.size()) {
            throw new IllegalStateException();
        }

        //We have our ordering and aligned offsets, generate an updater aswell as the layout

        String structLayout;
        {
            StringBuilder struct = new StringBuilder("{\n");
            for (var pair : layout.int2ObjectEntrySet()) {
                struct.append("\t").append(convertToGlslType(pair.getValue().type)).append(" ").append(pair.getValue().name).append(";\n");
            }
            struct.append("}");
            structLayout = struct.toString();
        }

        LongConsumer updater;
        {
            LongConsumer[] updaters = new LongConsumer[uniforms.size()];
            int i = 0;
            for (var pair : layout.int2ObjectEntrySet()) {
                updaters[i++] = pair.getValue().writingFactory.get(pair.getIntKey()*4L);
            }

            updater = ptr -> {
                for (var u : updaters) {
                    u.accept(ptr);
                }
            };//Writes all the uniforms to the locations
        }
        // std140 rounds the final block size to a vec4 even when the last field is scalar.
        return new StructLayout((pos * 4 + 15) & ~15, structLayout, updater);
    }

    private static LongConsumer createWriter(long offset, FunctionReturn ret, CachedUniform uniform) {
        if (uniform instanceof BooleanCachedUniform bcu) {
            return ptr->{ptr += offset;
                bcu.writeTo(ret);
                MemoryUtil.memPutInt(ptr, ret.booleanReturn?1:0);
            };
        } else if (uniform instanceof FloatCachedUniform fcu) {
            return ptr->{ptr += offset;
                fcu.writeTo(ret);
                MemoryUtil.memPutFloat(ptr, ret.floatReturn);
            };
        } else if (uniform instanceof IntCachedUniform icu) {
            return ptr->{ptr += offset;
                icu.writeTo(ret);
                MemoryUtil.memPutInt(ptr, ret.intReturn);
            };
        } else if (uniform instanceof Float2VectorCachedUniform v2fcu) {
            return ptr->{ptr += offset;
                v2fcu.writeTo(ret);
                ((Vector2f)ret.objectReturn).getToAddress(ptr);
            };
        } else if (uniform instanceof Float3VectorCachedUniform v3fcu) {
            return ptr->{ptr += offset;
                v3fcu.writeTo(ret);
                ((Vector3f)ret.objectReturn).getToAddress(ptr);
            };
        } else if (uniform instanceof Float4VectorCachedUniform v4fcu) {
            return ptr->{ptr += offset;
                v4fcu.writeTo(ret);
                ((Vector4f)ret.objectReturn).getToAddress(ptr);
            };
        } else if (uniform instanceof Int2VectorCachedUniform v2icu) {
            return ptr->{ptr += offset;
                v2icu.writeTo(ret);
                ((Vector2i)ret.objectReturn).getToAddress(ptr);
            };
        } else if (uniform instanceof Int3VectorCachedUniform v3icu) {
            return ptr->{ptr += offset;
                v3icu.writeTo(ret);
                ((Vector3i)ret.objectReturn).getToAddress(ptr);
            };
        } else if (uniform instanceof Float3MatrixCachedUniform matrix) {
            return ptr -> {
                matrix.writeTo(ret);
                Matrix3fc value = (Matrix3fc) ret.objectReturn;
                // std140 reserves a full 16-byte slot for each column, including the last.
                for (int column = 0; column < 3; column++) {
                    long base = ptr + offset + column * 16L;
                    for (int row = 0; row < 3; row++) {
                        MemoryUtil.memPutFloat(base + row * 4L, value.get(column, row));
                    }
                }
            };
        } else if (uniform instanceof Float4MatrixCachedUniform f4mcu) {
            return ptr->{ptr += offset;
                f4mcu.writeTo(ret);
                ((Matrix4f)ret.objectReturn).getToAddress(ptr);
            };
        } else {
            throw new IllegalStateException("Unknown uniform type " + uniform.getClass().getName());
        }
    }


    private static int P(int size, int align) {
        return size<<5|align;
    }
    private static int getSizeAndAlignment(UniformType type) {
        return switch (type) {
            case INT, FLOAT -> P(1,1);//Size, Alignment
            case MAT3 -> P(12,4);
            case MAT4 -> P(4*4,4);
            case VEC2, VEC2I -> P(2,2);
            case VEC3, VEC3I -> P(3,4);
            case VEC4, VEC4I -> P(4,4);
        };
    }
    private static int getUniformOrdering(UniformType type) {
        return switch (type) {
            case MAT3, MAT4, VEC4, VEC4I -> 0;
            case VEC2, VEC2I -> 1;
            case VEC3, VEC3I -> 2;
            case INT, FLOAT -> 3;
        };
    }

    record UniformWritingHolder(String name, UniformType type, Long2ObjectFunction<LongConsumer> writingFactory) {

    }
    private static List<UniformWritingHolder> createUniformSet(CustomUniforms cu, IrisShaderPatch patch) {
        return createUniformSet(cu, Set.copyOf(List.of(patch.getUniformList())), List.of());
    }

    static List<UniformWritingHolder> createUniformSet(CustomUniforms cu, Set<String> requested,
                                                       List<UniformWritingHolder> overrides) {
        List<UniformWritingHolder> uniforms = new ArrayList<>(overrides);
        Set<String> seenUniforms = new HashSet<>();
        for (var override : overrides) seenUniforms.add(override.name());
        //Iris 1.12 writes these uniforms itself for each draw call, so voxy reads the same captured state directly
        addDynamicUniform(uniforms, seenUniforms, requested, "entityId", UniformType.INT, offset->ptr->{
            MemoryUtil.memPutInt(ptr+offset, CapturedRenderingState.INSTANCE.getCurrentRenderedEntity());
        });
        addDynamicUniform(uniforms, seenUniforms, requested, "renderStage", UniformType.INT, offset->ptr->{
            MemoryUtil.memPutInt(ptr+offset, GbufferPrograms.getCurrentPhase().ordinal());
        });
        addDynamicUniform(uniforms, seenUniforms, requested, "gtextureId", UniformType.INT, offset->ptr->{
            MemoryUtil.memPutInt(ptr+offset, TextureTracker.INSTANCE.identity(TextureTracker.INSTANCE.getBoundTexture()));
        });
        addDynamicUniform(uniforms, seenUniforms, requested, "iris_currentAlphaTest", UniformType.FLOAT, offset->ptr->{
            MemoryUtil.memPutFloat(ptr+offset, CapturedRenderingState.INSTANCE.getCurrentAlphaTest());
        });
        addDynamicUniform(uniforms, seenUniforms, requested, "alphaTestRef", UniformType.FLOAT, offset->ptr->{
            MemoryUtil.memPutFloat(ptr+offset, CapturedRenderingState.INSTANCE.getCurrentAlphaTest());
        });

        //Frame uniforms: the common uniforms (camera, fog, voxy uniforms, ...) and the shader pack custom uniforms
        Set<String> requestedUniforms = new HashSet<>(requested);
        requestedUniforms.removeAll(seenUniforms);
        FunctionReturn cachedReturn = new FunctionReturn();
        for (CachedUniform uniform : cu.frameUniforms()) {
            if (!requestedUniforms.contains(uniform.getName())) {
                continue;
            }
            if (!seenUniforms.add(uniform.getName())) {
                throw new IllegalArgumentException("Already added uniform: " + uniform.getName());
            }
            uniforms.add(new UniformWritingHolder(uniform.getName(), Type.convert(uniform.getType()),offset->createWriter(offset, cachedReturn, uniform)));
        }

        requestedUniforms.removeAll(seenUniforms);
        if (!requestedUniforms.isEmpty()) {
            Logger.error("The following uniforms could not be found: [" + requestedUniforms.stream().sorted(String::compareToIgnoreCase).collect(Collectors.joining(","))+"]");
        }
        return uniforms;
    }

    private static void addDynamicUniform(List<UniformWritingHolder> uniforms, Set<String> seenUniforms,
                                          Set<String> requested, String name, UniformType type,
                                          Long2ObjectFunction<LongConsumer> supplier) {
        if (requested.contains(name) && seenUniforms.add(name)) {
            uniforms.add(new UniformWritingHolder(name, type, supplier));
        }
    }

    private record TextureWSampler(String name, IntSupplier texture, IntSupplier sampler) { }

    static boolean usesTrackedTexture2D(String type) {
        return switch (type) {
            case "sampler2D", "sampler2DShadow", "isampler2D", "usampler2D" -> true;
            default -> false;
        };
    }

    public record ImageSet(String layout, IntConsumer bindingFunction) {

    }
    private static ImageSet createImageSet(IrisRenderingPipeline ipipe, IrisShaderPatch patch) {
        var samplerDataSet = patch.getSamplerSet();
        if (samplerDataSet == null) return null;
        Set<String> samplerNameSet = new LinkedHashSet<>(samplerDataSet.keySet());
        if (samplerNameSet.isEmpty()) return null;
        Map<String, TextureWSampler> samplerSet = new LinkedHashMap<>();

        //Built up the external samplers list
        Map<String, IntSupplier> externalTextures = new HashMap<>();
        externalTextures.put("lightmap", LightMapHelper::getLightmapTextureId);


        SamplerHolder samplerBuilder = new SamplerHolder() {
            @Override
            public boolean hasSampler(String s) {
                return samplerNameSet.contains(s);
            }

            public boolean hasSampler(String... names) {
                for (var name : names) {
                    if (samplerNameSet.contains(name)) return true;
                }
                return false;
            }

            @Override
            public boolean addTextureSampler(TextureBinding binding, boolean defaultSampler, String... names) {
                boolean matched = false;
                for (String name : names) {
                    if (!hasSampler(name)) continue;
                    // The same texture can be requested by two aliases with different comparison modes.
                    boolean comparison = samplerDataSet.get(name).endsWith("Shadow");
                    samplerSet.put(name, new TextureWSampler(name, () -> getTextureId(binding),
                            () -> getSamplerId(binding, comparison)));
                    matched = true;
                }
                return matched;
            }

            @Override
            public void addExternalSampler(int texture, String... names) {
                for (String name : names) {
                    if (!hasSampler(name)) continue;
                    var ex = externalTextures.get(name);
                    samplerSet.put(name, new TextureWSampler(name, ex == null ? () -> texture : ex, () -> 0));
                }
            }
        };

        //Unsupported
        ImageHolder imageBuilder = new ImageHolder() {
            @Override
            public boolean hasImage(String s) {
                return false;
            }

            @Override
            public void addTextureImage(Supplier<GpuTextureView> texture, InternalTextureFormat internalTextureFormat, String s) {

            }

            @Override
            public void addImage(Supplier<IrisImage> image, InternalTextureFormat internalTextureFormat, String s) {

            }
        };

        ipipe.addGbufferOrShadowSamplers(samplerBuilder, imageBuilder, ipipe::getFlippedAfterPrepare, false, true, true, false, WorldRenderTargets.Phase.OPAQUE);

        //samplerSet contains our samplers
        if (samplerSet.size() != samplerNameSet.size()) {
            Logger.error("Did not find all requested samplers. Found [" + String.join(", ", samplerSet.keySet()) + "] expected " + samplerNameSet);
        }

        //TODO: generate a layout (defines) for all the samplers with the correct types

        StringBuilder builder = new StringBuilder();
        TextureWSampler[] samplers = new TextureWSampler[samplerSet.size()];
        boolean[] tracked = new boolean[samplers.length];
        int i = 0;
        for (var entry : samplerSet.values()) {
            samplers[i]=entry;

            String samplerType = samplerDataSet.get(entry.name);
            tracked[i] = usesTrackedTexture2D(samplerType);
            builder.append("layout(binding=(BASE_SAMPLER_BINDING_INDEX+").append(i).append(")) uniform ").append(samplerType).append(" ").append(entry.name).append(";\n");
            i++;
        }


        IntConsumer bindingFunction = base -> {
            // Iris uses the game's 2D binding cache, including on units above the
            // vanilla range. A raw DSA bind can leave a later pass sampling our
            // noise or shadow texture when Iris thinks its depth is still bound.
            var state = GlState.get();
            int previous = glGetInteger(GL_ACTIVE_TEXTURE);
            try {
                for (int j = 0; j < samplers.length; j++) {
                    int unit = j + base;
                    var ts = samplers[j];
                    int texture = ts.texture.getAsInt();
                    // Binding zero through DSA clears every target, including 2D.
                    if (tracked[j] || texture == 0) {
                        state._activeTexture(GL_TEXTURE0 + unit);
                        state._bindTexture(texture);
                    }
                    if (!tracked[j]) glBindTextureUnit(unit, texture);
                    int sampler = ts.sampler.getAsInt();
                    glBindSampler(unit, sampler == -1 ? 0 : sampler);
                }
            } finally {
                state._activeTexture(previous);
            }
        };
        return new ImageSet(builder.toString(), bindingFunction);
    }

    private static int getTextureId(TextureBinding binding) {
        if (binding.image() != null) {
            var image = binding.image().get();
            return image != null ? java.lang.Math.toIntExact(image.getView()) : 0;
        }
        var view = binding.texture().get();
        if (view == null || view.isClosed()) {
            return 0;
        }
        return ((GlTextureView) view).glId();
    }

    //Samplers that differ from an Iris sampler only in the comparison mode. They are shared by every pipeline build
    // and kept for the whole session, so rebuilding the Iris pipeline does not leak them. There are at most 32
    private static final Map<GlSampler.Description, GlSampler> SAMPLERS_WITH_CHANGED_COMPARISON = new HashMap<>();

    private static int getSamplerId(TextureBinding binding, boolean comparison) {
        var sampler = binding.sampler().get();
        if (sampler == null) {
            return -1;
        }
        var description = sampler.description();
        if (description.hardwareShadow() == comparison) {
            return sampler.getId();
        }
        var changed = new GlSampler.Description(description.linear(), description.linearMips(), description.mipmapped(), comparison, description.clamp());
        return SAMPLERS_WITH_CHANGED_COMPARISON.computeIfAbsent(changed, GlSampler::new).getId();
    }

    public record SSBOSet(String layout, IntConsumer bindingFunction){}
    private record SSBOBinding(int irisIndex, int bindingOffset) {}
    private static SSBOSet createSSBOLayouts(Int2ObjectMap<String> ssbos, ShaderStorageBufferHolder ssboStore) {
        if (ssbos.isEmpty()) return null;
        String header = "";
        if (ssbos.containsKey(-1)) header = ssbos.remove(-1);
        for (int index : ssbos.keySet()) {
            if (ssboStore == null || ssboStore.getBuffer(index) == null) {
                throw new ShaderLoadError("Missing Iris storage buffer " + index);
            }
        }
        StringBuilder builder = new StringBuilder(header);
        builder.append("\n");
        SSBOBinding[] bindings = new SSBOBinding[ssbos.size()];
        int i = 0;
        for (var entry : ssbos.int2ObjectEntrySet()) {
            var val = entry.getValue();
            bindings[i] = new SSBOBinding(entry.getIntKey(), i);
            builder.append("layout(binding = (BUFFER_BINDING_INDEX_BASE+").append(i).append(")) restrict buffer IrisBufferBinding").append(i);
            builder.append(" ").append(val).append(";\n");
            i++;
        }
        //ssboStore.getBufferIndex()
        IntConsumer bindingFunction = base->{
            for (var binding : bindings) {
                var buffer = (com.mojang.renderpearl.backend.opengl.GlBuffer) ssboStore.getBuffer(binding.irisIndex).buffer();
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, base+binding.bindingOffset, buffer.handle());
            }
        };
        return new SSBOSet(builder.toString(), bindingFunction);
    }
}

/**
 * The initial 26.4 port exposed supplier arrays. JVM field lookup includes the descriptor,
 * so its compiled readers still resolve these inherited fields. Source callers see the
 * original int arrays on IrisVoxyRenderPipelineData.
 */
abstract class IrisDrawTargetSuppliers {
    public final IntSupplier[] opaqueDrawTargets;
    public final IntSupplier[] translucentDrawTargets;

    IrisDrawTargetSuppliers(IntSupplier[] opaqueDrawTargets, IntSupplier[] translucentDrawTargets) {
        this.opaqueDrawTargets = opaqueDrawTargets;
        this.translucentDrawTargets = translucentDrawTargets;
    }
}
