package me.cortex.voxy.client.core.vk;

import me.cortex.voxy.client.core.gl.shader.ShaderType;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static me.cortex.voxy.client.core.vk.VkUtil.check;
import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

//Unified pipeline wrapper for the pure-VK path: an explicit binding table
// (set 0, ordinary descriptor sets — Minecraft's device does not enable
// VK_KHR_push_descriptor, so vkCreateDescriptorSetLayout rejects the push
// flag), an optional push-constant range, and either a compute stage or a
// vert+frag pair with classic render passes.
//
//Binding numbers mirror the (possibly remapped) layout(binding=N) declarations
// of the VK shader variants; see assets/voxy/shaders/lod/vk/.
public final class VkShaderPipeline {
    public static final int T_UBO = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
    public static final int T_SSBO = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
    public static final int T_SAMPLER = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
    public static final int T_IMAGE = VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;

    //Interned descriptor set layouts, per device and keyed by the exact binding table and
    // stages, so pipelines sharing a binding table reuse one layout handle. A hash of the table
    // was the key before; two different tables with the same hash would have shared a layout.
    //They live until Minecraft closes the device (destroyCachedLayouts).
    private static final Map<Long, Map<LayoutKey, Long>> LAYOUT_CACHE = new ConcurrentHashMap<>();

    private record LayoutKey(List<Binding> bindings, int stages) {}

    private final VkFrameCtx ctx;
    public final long descriptorSetLayout;
    public final long pipelineLayout;
    public final long pipeline;
    public final boolean packOutputs;
    public record Blend(int srcRgb, int dstRgb, int srcAlpha, int dstAlpha) {}
    private boolean freed;
    private final boolean compute;
    private final int pushStages;
    private final List<Binding> bindings;

    // Most passes need only a handful of sets. Allocate in small pages and
    // retain the original 1024-set ceiling per pipeline.
    private static final int PAGE_SETS = 32;
    private final List<Long> pools = new ArrayList<>();
    private final DescriptorRing descriptors = new DescriptorRing();

    static final class DescriptorRing {
        private final long[] sets = new long[1024];
        private final long[] lastUse = new long[sets.length];
        private int next;

        DescriptorRing() {
            java.util.Arrays.fill(lastUse, -1);
        }

        boolean available(long retired) {
            return lastUse[next] <= retired;
        }

        long acquire(long frame, long retired, java.util.function.Supplier<long[]> allocatePage) {
            if (!available(retired)) throw new IllegalStateException("All 1024 descriptor sets are in flight");
            // Prefer reusing a retired page over growing the pool for a long session.
            if (sets[next] == VK_NULL_HANDLE && next > 0 && lastUse[next - 1] <= retired) next = 0;
            if (sets[next] == VK_NULL_HANDLE) {
                System.arraycopy(allocatePage.get(), 0, sets, next, PAGE_SETS);
            }
            long set = sets[next];
            lastUse[next] = frame;
            next = (next + 1) % sets.length;
            return set;
        }
    }

    public record Binding(int binding, int type) {}

    public static Binding ubo(int b) { return new Binding(b, T_UBO); }
    public static Binding ssbo(int b) { return new Binding(b, T_SSBO); }
    public static Binding sampler(int b) { return new Binding(b, T_SAMPLER); }
    public static Binding image(int b) { return new Binding(b, T_IMAGE); }

    //=============================== Compute ===============================

    public VkShaderPipeline(VkFrameCtx ctx, String name, String computeGlsl, int pushConstantBytes, List<Binding> bindings) {
        this.ctx = ctx;
        this.compute = true;
        this.packOutputs = false;
        this.pushStages = VK_SHADER_STAGE_COMPUTE_BIT;
        this.bindings = List.copyOf(bindings);
        var vctx = ctx.vk();
        try (MemoryStack stack = stackPush()) {
            long module = createModule(vctx, ShadercCompiler.compile(computeGlsl, ShaderType.COMPUTE, name), stack);
            long layout = VK_NULL_HANDLE;
            try {
                this.descriptorSetLayout = createSetLayout(vctx, stack, bindings, VK_SHADER_STAGE_COMPUTE_BIT);
                this.pipelineLayout = layout = createPipelineLayout(vctx, stack, this.descriptorSetLayout, pushConstantBytes, VK_SHADER_STAGE_COMPUTE_BIT);

                var cpci = VkComputePipelineCreateInfo.calloc(1, stack).sType$Default().layout(this.pipelineLayout);
                cpci.stage().sType$Default().stage(VK_SHADER_STAGE_COMPUTE_BIT).module(module).pName(stack.UTF8("main"));
                var pPipe = stack.mallocLong(1);
                check(vkCreateComputePipelines(vctx.device, VK_NULL_HANDLE, cpci, null, pPipe), "vkCreateComputePipelines(" + name + ")");
                this.pipeline = pPipe.get(0);
                ctx.registerPipeline(this);
                VkDiagnostics.pipeline(vctx, pipeline, name);
            } catch (RuntimeException | Error failure) {
                vkDestroyPipelineLayout(vctx.device, layout, null);
                throw failure;
            } finally {
                //The pipeline no longer needs its module once it exists (the spec allows destroying a
                // module while pipelines built from it are in use), so nothing has to track it.
                vkDestroyShaderModule(vctx.device, module, null);
            }
        }
    }

    //=============================== Graphics ===============================

    public static final class GfxDesc {
        public String name;
        public String vertGlsl, fragGlsl;
        public int pushConstantBytes;
        public List<Binding> bindings = new ArrayList<>();
        public int colorFormat;           //VK_FORMAT_UNDEFINED for depth-only
        public int[] packFormats;
        public Blend[] packBlends;
        public int depthFormat;           //VK_FORMAT_UNDEFINED for no depth attachment
        public int stencilFormat;         //VK_FORMAT_UNDEFINED unless depth-stencil has stencil
        public boolean depthTest = true, depthWrite = true;
        public int depthCompare = VK_COMPARE_OP_LESS_OR_EQUAL;
        public boolean blend = false;      //standard alpha blend when true
        public boolean colorWrite = true;
        public boolean stencilTestEqual1 = false;//stencil func EQUAL ref=1, keep (LOD terrain masking)
        //Stencil func EQUAL ref=1, and on pass INCREMENT: the first fragment of a pixel turns
        //the stencil from 1 to 2, so every later fragment of the same pass fails the test.
        //One blend per pixel, whatever the depth values do.
        public boolean stencilConsumeOnce = false;
        //Stencil func LESS_OR_EQUAL ref=1, keep: passes where the stencil is 1 or more. The LOD draws where vanilla
        //terrain is absent (stencil 1), also on pixels an earlier stencilConsumeOnce pass turned to 2.
        public boolean stencilTestAtLeast1 = false;
        public boolean stencilWriteAlways1 = false;//stencil ALWAYS -> write stencilWriteRef (depth setup pass)
        public int stencilWriteRef = 1;
        //A stencil test given in full, for passes that test and write single bits of the stencil. When set, it
        //replaces the boolean modes above.
        public StencilRule stencilRule = null;
        //A depth bias, as in VkPipelineRasterizationStateCreateInfo. The constant part counts steps of the last bit of
        //the largest depth in the primitive (for a float depth format); the slope part counts the depth change across
        //one pixel. Both 0 leave the bias off.
        public float depthBiasConstant = 0f, depthBiasSlope = 0f;
        public int topology = VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST;
        //Which classic render pass this pipeline is built for (see VkRenderPasses);
        //the pass must have the same attachment formats as the pipeline.
        public String renderPassUsage = VkRenderPasses.LOAD;

        /** A copy of every field, for a pipeline that differs from this one in a few of them. */
        public GfxDesc copy() {
            var c = new GfxDesc();
            c.name = this.name;
            c.vertGlsl = this.vertGlsl;
            c.fragGlsl = this.fragGlsl;
            c.pushConstantBytes = this.pushConstantBytes;
            c.bindings = new ArrayList<>(this.bindings);
            c.colorFormat = this.colorFormat;
            c.packFormats = this.packFormats;
            c.packBlends = this.packBlends;
            c.depthFormat = this.depthFormat;
            c.stencilFormat = this.stencilFormat;
            c.depthTest = this.depthTest;
            c.depthWrite = this.depthWrite;
            c.depthCompare = this.depthCompare;
            c.blend = this.blend;
            c.colorWrite = this.colorWrite;
            c.stencilTestEqual1 = this.stencilTestEqual1;
            c.stencilConsumeOnce = this.stencilConsumeOnce;
            c.stencilTestAtLeast1 = this.stencilTestAtLeast1;
            c.stencilWriteAlways1 = this.stencilWriteAlways1;
            c.stencilWriteRef = this.stencilWriteRef;
            c.stencilRule = this.stencilRule;
            c.depthBiasConstant = this.depthBiasConstant;
            c.depthBiasSlope = this.depthBiasSlope;
            c.topology = this.topology;
            c.renderPassUsage = this.renderPassUsage;
            return c;
        }
    }

    /**
     * One stencil test, the same for front and back faces. The fragment passes where
     * {@code (reference & compareMask) compareOp (stored & compareMask)}; when it also passes the depth test,
     * {@code passOp} changes the bits in {@code writeMask}. A fragment that fails either test changes nothing.
     */
    public record StencilRule(int compareOp, int reference, int compareMask, int writeMask, int passOp) {}

    private static boolean isStripTopology(int topology) {
        return topology == VK_PRIMITIVE_TOPOLOGY_LINE_STRIP
                || topology == VK_PRIMITIVE_TOPOLOGY_TRIANGLE_STRIP
                || topology == VK_PRIMITIVE_TOPOLOGY_TRIANGLE_FAN
                || topology == VK_PRIMITIVE_TOPOLOGY_LINE_STRIP_WITH_ADJACENCY
                || topology == VK_PRIMITIVE_TOPOLOGY_TRIANGLE_STRIP_WITH_ADJACENCY;
    }

    public VkShaderPipeline(VkFrameCtx ctx, GfxDesc d) {
        this.ctx = ctx;
        this.compute = false;
        this.packOutputs = d.packFormats != null;
        this.pushStages = VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT;
        this.bindings = List.copyOf(d.bindings);
        var vctx = ctx.vk();
        long vertModule = VK_NULL_HANDLE;
        long fragModule = VK_NULL_HANDLE;
        long layout = VK_NULL_HANDLE;
        try (MemoryStack stack = stackPush()) {
            vertModule = createModule(vctx, ShadercCompiler.compile(d.vertGlsl, ShaderType.VERTEX, d.name + ".vert"), stack);
            fragModule = createModule(vctx, ShadercCompiler.compile(d.fragGlsl, ShaderType.FRAGMENT, d.name + ".frag"), stack);
            this.descriptorSetLayout = createSetLayout(vctx, stack, d.bindings, this.pushStages);
            this.pipelineLayout = layout = createPipelineLayout(vctx, stack, this.descriptorSetLayout, d.pushConstantBytes, this.pushStages);

            var stages = VkPipelineShaderStageCreateInfo.calloc(2, stack);
            stages.get(0).sType$Default().stage(VK_SHADER_STAGE_VERTEX_BIT).module(vertModule).pName(stack.UTF8("main"));
            stages.get(1).sType$Default().stage(VK_SHADER_STAGE_FRAGMENT_BIT).module(fragModule).pName(stack.UTF8("main"));

            var vertexInput = VkPipelineVertexInputStateCreateInfo.calloc(stack).sType$Default();//vertex pulling
            me.cortex.voxy.common.Logger.info("Voxy pipeline " + d.name + " vertex input: bindings="
                    + vertexInput.vertexBindingDescriptionCount() + " attributes="
                    + vertexInput.vertexAttributeDescriptionCount());
            //MoltenVK/Metal cannot disable primitive restart for strip/fan topologies (VK_ERROR_FEATURE_NOT_PRESENT),
            //so enable it for those. It must stay VK_FALSE for list topologies (spec VUID-...-topology-06252 without
            //primitiveTopologyListRestart). Restart has no effect on our non-indexed strip draws, so this is safe.
            var inputAssembly = VkPipelineInputAssemblyStateCreateInfo.calloc(stack).sType$Default()
                    .topology(d.topology)
                    .primitiveRestartEnable(isStripTopology(d.topology));
            //Dynamic viewport+scissor: one pipeline survives resizes
            var dynamicState = VkPipelineDynamicStateCreateInfo.calloc(stack).sType$Default()
                    .pDynamicStates(stack.ints(VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR));
            var viewportState = VkPipelineViewportStateCreateInfo.calloc(stack).sType$Default()
                    .viewportCount(1).scissorCount(1);
            var raster = VkPipelineRasterizationStateCreateInfo.calloc(stack).sType$Default()
                    .polygonMode(VK_POLYGON_MODE_FILL).cullMode(VK_CULL_MODE_NONE)//GL path disables cull face
                    .frontFace(VK_FRONT_FACE_COUNTER_CLOCKWISE).lineWidth(1)
                    .depthBiasEnable(d.depthBiasConstant != 0f || d.depthBiasSlope != 0f)
                    .depthBiasConstantFactor(d.depthBiasConstant).depthBiasSlopeFactor(d.depthBiasSlope);
            var msaa = VkPipelineMultisampleStateCreateInfo.calloc(stack).sType$Default()
                    .rasterizationSamples(VK_SAMPLE_COUNT_1_BIT);

            var depthState = VkPipelineDepthStencilStateCreateInfo.calloc(stack).sType$Default()
                    .depthTestEnable(d.depthTest).depthWriteEnable(d.depthWrite).depthCompareOp(d.depthCompare);
            if (d.stencilRule != null || d.stencilTestEqual1 || d.stencilWriteAlways1 || d.stencilConsumeOnce
                    || d.stencilTestAtLeast1) {
                depthState.stencilTestEnable(true);
                var op = depthState.front();
                if (d.stencilRule != null) {
                    var rule = d.stencilRule;
                    op.failOp(VK_STENCIL_OP_KEEP).passOp(rule.passOp()).depthFailOp(VK_STENCIL_OP_KEEP)
                            .compareOp(rule.compareOp()).compareMask(rule.compareMask())
                            .writeMask(rule.writeMask()).reference(rule.reference());
                } else if (d.stencilWriteAlways1) {
                    op.failOp(VK_STENCIL_OP_KEEP).passOp(VK_STENCIL_OP_REPLACE).depthFailOp(VK_STENCIL_OP_KEEP)
                            .compareOp(VK_COMPARE_OP_ALWAYS).compareMask(0xFF).writeMask(0xFF).reference(d.stencilWriteRef);
                } else if (d.stencilConsumeOnce) {
                    op.failOp(VK_STENCIL_OP_KEEP).passOp(VK_STENCIL_OP_INCREMENT_AND_CLAMP)
                            .depthFailOp(VK_STENCIL_OP_KEEP)
                            .compareOp(VK_COMPARE_OP_EQUAL).compareMask(0xFF).writeMask(0xFF).reference(1);
                } else if (d.stencilTestAtLeast1) {
                    //The test is reference OP stored value, so 1 <= stencil
                    op.failOp(VK_STENCIL_OP_KEEP).passOp(VK_STENCIL_OP_KEEP).depthFailOp(VK_STENCIL_OP_KEEP)
                            .compareOp(VK_COMPARE_OP_LESS_OR_EQUAL).compareMask(0xFF).writeMask(0x00).reference(1);
                } else {
                    op.failOp(VK_STENCIL_OP_KEEP).passOp(VK_STENCIL_OP_KEEP).depthFailOp(VK_STENCIL_OP_KEEP)
                            .compareOp(VK_COMPARE_OP_EQUAL).compareMask(0xFF).writeMask(0x00).reference(1);
                }
                depthState.back(depthState.front());
            }

            int[] formats = d.packFormats != null ? d.packFormats
                    : d.colorFormat == VK_FORMAT_UNDEFINED ? new int[0] : new int[]{d.colorFormat};
            var blend = VkPipelineColorBlendStateCreateInfo.calloc(stack).sType$Default();
            var renderingInfo = VkPipelineRenderingCreateInfo.calloc(stack).sType$Default()
                    .depthAttachmentFormat(d.depthFormat)
                    .stencilAttachmentFormat(d.stencilFormat);
            if (formats.length > 0) {
                var states = VkPipelineColorBlendAttachmentState.calloc(formats.length, stack);
                for (int i = 0; i < formats.length; i++) {
                    var state = states.get(i).colorWriteMask(d.colorWrite ? 0xf : 0);
                    Blend rule = d.packBlends == null ? null : d.packBlends[i];
                    if (rule != null) {
                        state.blendEnable(true).srcColorBlendFactor(rule.srcRgb()).dstColorBlendFactor(rule.dstRgb())
                                .srcAlphaBlendFactor(rule.srcAlpha()).dstAlphaBlendFactor(rule.dstAlpha());
                    } else if (d.packBlends == null && d.blend) {
                        state.blendEnable(true).srcColorBlendFactor(VK_BLEND_FACTOR_SRC_ALPHA)
                                .dstColorBlendFactor(VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA)
                                .srcAlphaBlendFactor(VK_BLEND_FACTOR_ONE)
                                .dstAlphaBlendFactor(VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA);
                    }
                }
                blend.pAttachments(states);
                renderingInfo.pColorAttachmentFormats(stack.ints(formats));
            }

            var gpci = VkGraphicsPipelineCreateInfo.calloc(1, stack).sType$Default()
                    .pNext(renderingInfo)
                    .subpass(0)
                    .pStages(stages)
                    .pVertexInputState(vertexInput)
                    .pInputAssemblyState(inputAssembly)
                    .pViewportState(viewportState)
                    .pRasterizationState(raster)
                    .pMultisampleState(msaa)
                    .pDepthStencilState(depthState)
                    .pColorBlendState(blend)
                    .pDynamicState(dynamicState)
                    .layout(this.pipelineLayout);
            var pPipe = stack.mallocLong(1);
            check(vkCreateGraphicsPipelines(vctx.device, VK_NULL_HANDLE, gpci, null, pPipe), "vkCreateGraphicsPipelines(" + d.name + ")");
            this.pipeline = pPipe.get(0);
            ctx.registerPipeline(this);
            VkDiagnostics.pipeline(vctx, pipeline, d.name);
        } catch (RuntimeException | Error failure) {
            vkDestroyPipelineLayout(vctx.device, layout, null);
            throw failure;
        } finally {
            //As in the compute constructor: the pipeline no longer needs its modules once it exists.
            //vkDestroyShaderModule ignores VK_NULL_HANDLE, so a failed compile leaves nothing behind.
            vkDestroyShaderModule(vctx.device, vertModule, null);
            vkDestroyShaderModule(vctx.device, fragModule, null);
        }
    }

    //=============================== Shared ===============================

    private static long createModule(VulkanContext vctx, ByteBuffer spv, MemoryStack stack) {
        var smci = VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(spv);
        var pMod = stack.mallocLong(1);
        check(vkCreateShaderModule(vctx.device, smci, null, pMod), "vkCreateShaderModule");
        return pMod.get(0);
    }

    private static long createSetLayout(VulkanContext vctx, MemoryStack stack, List<Binding> bindings, int stages) {
        //Pipelines with identical binding tables (the terrain passes share one bindings list)
        // reuse one VkDescriptorSetLayout handle instead of each building its own.
        var key = new LayoutKey(List.copyOf(bindings), stages);
        long deviceAddr = vctx.device.address();
        var perDevice = LAYOUT_CACHE.computeIfAbsent(deviceAddr, k -> new ConcurrentHashMap<>());
        Long cached = perDevice.get(key);
        if (cached != null) return cached;

        var lb = VkDescriptorSetLayoutBinding.calloc(bindings.size(), stack);
        for (int i = 0; i < bindings.size(); i++) {
            var b = bindings.get(i);
            lb.get(i).binding(b.binding()).descriptorType(b.type()).descriptorCount(1).stageFlags(stages);
        }
        var dslci = VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default()
                .pBindings(lb);
        var pDsl = stack.mallocLong(1);
        check(vkCreateDescriptorSetLayout(vctx.device, dslci, null, pDsl), "vkCreateDescriptorSetLayout");
        long handle = pDsl.get(0);
        perDevice.put(key, handle);
        return handle;
    }

    private static long createPipelineLayout(VulkanContext vctx, MemoryStack stack, long setLayout, int pushBytes, int pushStages) {
        var plci = VkPipelineLayoutCreateInfo.calloc(stack).sType$Default().pSetLayouts(stack.longs(setLayout));
        if (pushBytes > 0) {
            var range = VkPushConstantRange.calloc(1, stack).stageFlags(pushStages).offset(0).size(pushBytes);
            plci.pPushConstantRanges(range);
        }
        var pPl = stack.mallocLong(1);
        check(vkCreatePipelineLayout(vctx.device, plci, null, pPl), "vkCreatePipelineLayout");
        return pPl.get(0);
    }

    public void bind(VkCommandBuffer cmd) {
        vkCmdBindPipeline(cmd, this.compute ? VK_PIPELINE_BIND_POINT_COMPUTE : VK_PIPELINE_BIND_POINT_GRAPHICS, this.pipeline);
    }

    public void pushConstants(VkCommandBuffer cmd, ByteBuffer data) {
        vkCmdPushConstants(cmd, this.pipelineLayout, this.pushStages, 0, data);
    }

    /**
     * Whether the descriptor set layout has this binding. A caller that shares one binder chain between pipelines
     * checks this before writing a binding only some of them have, since a write to a binding the layout lacks is
     * invalid.
     */
    public boolean hasBinding(int binding) {
        for (var b : this.bindings) {
            if (b.binding() == binding) return true;
        }
        return false;
    }

    /** Accumulates descriptor writes then pushes them; render-thread scratch use only. */
    public Binder binder() {
        return new Binder(this);
    }

    public static final class Binder implements AutoCloseable {
        private final VkShaderPipeline owner;
        private final MemoryStack stack = stackPush();
        private final List<VkWriteDescriptorSet> writes = new ArrayList<>();

        private Binder(VkShaderPipeline owner) {
            this.owner = owner;
        }

        public Binder buffer(int binding, int type, long buffer, long offset, long range) {
            if (buffer == 0) {
                me.cortex.voxy.common.Logger.warn("Voxy VK: descriptor binding " + binding + " has a null buffer, skipped");
                return this;
            }
            var info = VkDescriptorBufferInfo.calloc(1, this.stack).buffer(buffer).offset(offset).range(range);
            var write = VkWriteDescriptorSet.calloc(this.stack).sType$Default()
                    .dstBinding(binding).descriptorType(type).descriptorCount(1).pBufferInfo(info);
            this.writes.add(write);
            return this;
        }

        public Binder ubo(int binding, VkBuffer buffer) { return this.buffer(binding, T_UBO, buffer.buffer, 0, buffer.size()); }
        public Binder ssbo(int binding, VkBuffer buffer) { return this.buffer(binding, T_SSBO, buffer.buffer, 0, buffer.size()); }
        public Binder ssbo(int binding, long rawBuffer, long offset, long range) { return this.buffer(binding, T_SSBO, rawBuffer, offset, range); }

        public Binder sampler(int binding, long imageView, long sampler, int layout) {
            if (imageView == 0 || sampler == 0) {
                me.cortex.voxy.common.Logger.warn("Voxy VK: descriptor binding " + binding + " has a null image view or sampler, skipped (view=0x"
                        + Long.toHexString(imageView) + " sampler=0x" + Long.toHexString(sampler) + ")");
                return this;
            }
            var info = VkDescriptorImageInfo.calloc(1, this.stack).sampler(sampler).imageView(imageView).imageLayout(layout);
            var write = VkWriteDescriptorSet.calloc(this.stack).sType$Default()
                    .dstBinding(binding).descriptorType(T_SAMPLER).descriptorCount(1).pImageInfo(info);
            this.writes.add(write);
            return this;
        }

        public Binder image(int binding, long imageView) {
            if (imageView == 0) {
                me.cortex.voxy.common.Logger.warn("Voxy VK: descriptor binding " + binding + " has a null image view, skipped");
                return this;
            }
            var info = VkDescriptorImageInfo.calloc(1, this.stack).imageView(imageView).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
            var write = VkWriteDescriptorSet.calloc(this.stack).sType$Default()
                    .dstBinding(binding).descriptorType(T_IMAGE).descriptorCount(1).pImageInfo(info);
            this.writes.add(write);
            return this;
        }

        public void push(VkCommandBuffer cmd) {
            if (this.writes.isEmpty()) return;
            long set = this.owner.allocateSet();
            var buf = VkWriteDescriptorSet.calloc(this.writes.size(), this.stack);
            for (int i = 0; i < this.writes.size(); i++) {
                var write = this.writes.get(i);
                write.dstSet(set);
                buf.put(i, write);
            }
            //absolute puts leave the position at 0, vkUpdateDescriptorSets needs the limit
            buf.position(this.writes.size()).flip();
            vkUpdateDescriptorSets(this.owner.ctx.vk().device, buf, null);
            vkCmdBindDescriptorSets(cmd,
                    this.owner.compute ? VK_PIPELINE_BIND_POINT_COMPUTE : VK_PIPELINE_BIND_POINT_GRAPHICS,
                    this.owner.pipelineLayout, 0, this.stack.longs(set), null);
        }

        @Override
        public void close() {
            this.stack.close();
        }
    }

    /** Next descriptor set of the ring, allocated on first use. */
    private long allocateSet() {
        if (freed) throw new IllegalStateException("Descriptor request on a freed Vulkan pipeline");
        if (!descriptors.available(ctx.lastRetiredFrame())) ctx.awaitSubmittedWork();
        return descriptors.acquire(ctx.currentFrame(), ctx.lastRetiredFrame(), this::createPage);
    }

    private long[] createPage() {
        var vctx = this.ctx.vk();
        int[] types = {T_UBO, T_SSBO, T_SAMPLER, T_IMAGE};
        int[] counts = new int[types.length];
        for (var b : this.bindings) {
            for (int i = 0; i < types.length; i++) {
                if (types[i] == b.type()) counts[i]++;
            }
        }
        try (var stack = stackPush()) {
            int kinds = 0;
            for (int c : counts) if (c != 0) kinds++;
            var sizes = VkDescriptorPoolSize.calloc(Math.max(1, kinds), stack);
            int sizeIndex = 0;
            for (int i = 0; i < types.length; i++) {
                if (counts[i] != 0) {
                    sizes.get(sizeIndex++).type(types[i]).descriptorCount(counts[i] * PAGE_SETS);
                }
            }
            var pci = VkDescriptorPoolCreateInfo.calloc(stack).sType$Default()
                    .maxSets(PAGE_SETS).pPoolSizes(kinds == 0 ? sizes.position(0).limit(0) : sizes);
            var pPool = stack.mallocLong(1);
            check(vkCreateDescriptorPool(vctx.device, pci, null, pPool), "vkCreateDescriptorPool");
            try {
                var layouts = stack.mallocLong(PAGE_SETS);
                var pSets = stack.mallocLong(PAGE_SETS);
                for (int i = 0; i < PAGE_SETS; i++) layouts.put(i, this.descriptorSetLayout);
                var ai = VkDescriptorSetAllocateInfo.calloc(stack).sType$Default()
                        .descriptorPool(pPool.get(0)).pSetLayouts(layouts);
                check(vkAllocateDescriptorSets(vctx.device, ai, pSets), "vkAllocateDescriptorSets");
                long[] page = new long[PAGE_SETS];
                pSets.get(page);
                this.pools.add(pPool.get(0));
                return page;
            } catch (RuntimeException | Error failure) {
                vkDestroyDescriptorPool(vctx.device, pPool.get(0), null);
                throw failure;
            }
        }
    }

    /**
     * Destroys the pipeline, its pipeline layout and its descriptor pools once no frame in flight
     * can use them (see {@link VkFrameCtx#deferDestroy(Runnable)}). Pipelines are freed and rebuilt
     * during play, when the frame Minecraft submitted last may still be running on the GPU.
     * A second call does nothing.
     *
     * <p>The descriptor set layout is shared with every pipeline of the same binding table, so it
     * stays until {@link #destroyCachedLayouts} runs.
     */
    public void free() {
        if (this.freed) return;
        this.freed = true;
        this.ctx.unregisterPipeline(this);
        var device = this.ctx.vk().device;
        long[] pools = this.pools.stream().mapToLong(Long::longValue).toArray();
        long pipeline = this.pipeline;
        long pipelineLayout = this.pipelineLayout;
        this.pools.clear();
        this.ctx.deferDestroy(() -> {
            for (long pool : pools) {
                vkDestroyDescriptorPool(device, pool, null);
            }
            vkDestroyPipeline(device, pipeline, null);
            vkDestroyPipelineLayout(device, pipelineLayout, null);
        });
    }

    /**
     * Destroys the shared descriptor set layouts of {@code device}. Called only while Minecraft
     * closes that device, after every pipeline that uses them has been destroyed or abandoned.
     */
    public static void destroyCachedLayouts(VkDevice device) {
        var layouts = LAYOUT_CACHE.remove(device.address());
        if (layouts == null) return;
        for (long layout : layouts.values()) {
            vkDestroyDescriptorSetLayout(device, layout, null);
        }
    }
}
