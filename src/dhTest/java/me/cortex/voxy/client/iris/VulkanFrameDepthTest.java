package me.cortex.voxy.client.iris;

import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.irisshaders.iris.gl.sampler.SamplerHolder;
import net.irisshaders.iris.samplers.SamplerHeapLayout;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;

/** Exercise the actual Voxy depth bindings before the first frame and at resize. */
public final class VulkanFrameDepthTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    public static final class Bindings implements SamplerHolder {
        private final Map<String, TextureBinding> bindings = new HashMap<>();

        public Bindings() {
            VoxySamplers.addFrameSamplers(null, this);
            check(bindings.size() == 2, "expected two Vulkan terrain depth bindings");
        }

        public boolean hasSampler(String name) { return true; }
        public void addExternalSampler(int id, String... names) { throw new AssertionError(); }
        public boolean addTextureSampler(TextureBinding binding, boolean fallback, String... names) {
            check(names.length == 1 && !fallback && bindings.put(names[0], binding) == null, "duplicate depth slot");
            return true;
        }

        public long view(boolean translucent) {
            var binding = bindings.get(translucent ? "vxDepthTexTrans" : "vxDepthTexOpaque");
            return binding.resolve(SamplerHeapLayout.Type.SAMPLER2D).image().getView();
        }

        public void expectBoth(long handle) {
            check(view(false) == handle && view(true) == handle, "wrong fallback depth binding");
        }
    }

    private enum Failure { NONE, CREATE, CLEAR, VIEW, ZERO }

    private static <T> T mock(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }

    private Failure failure = Failure.NONE;
    private int textures, views, clears, closedTextures, closedViews;
    private final CommandEncoder encoder = mock(CommandEncoder.class, (p, method, args) -> {
        check(method.getName().equals("clearDepthTexture") && args[1].equals(0.0), "clear depth");
        if (failure == Failure.CLEAR) throw new IllegalStateException("injected clear failure");
        clears++;
        return null;
    });

    private final GpuDevice device = mock(GpuDevice.class, (p, method, args) -> switch (method.getName()) {
        case "createCommandEncoder" -> encoder;
        case "createTexture" -> {
            if (failure == Failure.CREATE) throw new IllegalStateException("injected texture failure");
            check((int) args[3] > 0 && (int) args[4] > 0, "empty texture");
            textures++;
            yield mock(GpuTexture.class, (t, m, values) -> {
                check(m.getName().equals("close"), "unexpected texture operation");
                closedTextures++;
                return null;
            });
        }
        case "createTextureView" -> {
            if (failure == Failure.VIEW) throw new IllegalStateException("injected view failure");
            views++;
            yield mock(GpuTextureView.class, (v, m, values) -> {
                check(m.getName().equals("close"), "unexpected view operation");
                closedViews++;
                return null;
            });
        }
        default -> throw new AssertionError(method);
    });

    private void prepare(int width, int height, IrisShaderPatch patch) {
        VulkanVoxyFrame.prepareDepth(width, height, patch, device, v -> failure == Failure.ZERO ? 0 : views);
    }

    // Pin the injection point against the installed Iris version. Its first
    // descriptor heap is constructed before beginLevelRendering can run.
    private static void constructorOrder() throws Exception {
        var node = new ClassNode();
        try (var in = VulkanFrameDepthTest.class.getResourceAsStream("/net/irisshaders/iris/pipeline/IrisRenderingPipeline.class")) {
            new ClassReader(in).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        }
        int resets = 0, assignments = 0, heaps = 0;
        for (var method : node.methods) {
            if (!method.name.equals("<init>")) continue;
            for (var step : method.instructions) {
                if (step instanceof MethodInsnNode call && call.name.equals("resetPrintState")) resets++;
                if (step instanceof FieldInsnNode field && field.getOpcode() == Opcodes.PUTFIELD
                        && field.owner.equals(node.name) && field.name.equals("renderTargets")) {
                    check(resets == 1 && heaps == 0, "Vulkan depth hook outside initialization window");
                    assignments++;
                }
                if (step instanceof MethodInsnNode call && call.name.equals("beginFrame")
                        && call.owner.endsWith("/PackSamplers")) {
                    check(assignments == 1, "sampler heap initialized before render targets");
                    heaps++;
                }
            }
        }
        check(assignments == 1 && heaps == 1, "Iris constructor changed");
    }

    public static void verify() throws Exception {
        constructorOrder();
        var test = new VulkanFrameDepthTest();
        var patch = IrisShaderPatch.parse(null, """
                {"version":1,"uniforms":[],"opaquePatchData":"opaque","opaqueDrawBuffers":[0],
                "translucentDrawBuffers":[1],"renderScale":[0.5,0.75]}
                """, ignored -> null);
        try {
            test.prepare(18, 12, patch);
            var bindings = new Bindings();
            bindings.expectBoth(1);
            test.prepare(18, 12, patch);
            check(test.clears == 1 && test.textures == 1 && test.views == 1, "duplicate first-frame clear");
            for (var fail : new Failure[]{Failure.CREATE, Failure.CLEAR, Failure.VIEW, Failure.ZERO}) {
                test.failure = fail;
                try {
                    test.prepare(22, 14, patch);
                    throw new AssertionError("accepted " + fail);
                } catch (IllegalStateException expected) {
                    check(expected.getMessage().startsWith(fail == Failure.ZERO ? "Missing Vulkan" : "injected"),
                            "unexpected failure " + expected);
                }
                bindings.expectBoth(1);
                check(VulkanVoxyFrame.width(false, 0) == 9 && VulkanVoxyFrame.height(true, 0) == 9,
                        "resize overwrote previous extent");
                check(test.textures - test.closedTextures == 1 && test.views - test.closedViews == 1, "resize leak");
            }
            test.failure = Failure.NONE;
            test.prepare(22, 14, patch);
            bindings.expectBoth(3);
            check(VulkanVoxyFrame.width(false, 0) == 11 && VulkanVoxyFrame.height(true, 0) == 10, "scaled resize");
            test.prepare(0, 14, patch);
            bindings.expectBoth(4);
            check(VulkanVoxyFrame.width(false, 0) == 1 && VulkanVoxyFrame.height(true, 0) == 1, "minimized");
            test.prepare(32, 18, null);
            bindings.expectBoth(5);
            check(VulkanVoxyFrame.width(false, 0) == 32 && VulkanVoxyFrame.height(true, 0) == 18, "unscaled");
        } finally {
            VulkanVoxyFrame.clear();
            VulkanVoxyFrame.clear();
        }
        check(test.textures == test.closedTextures && test.views == test.closedViews, "Vulkan depth release");
        System.out.println("PASS Iris Vulkan constructor order, both depth slots, one initial clear, four resize failures, recovery and teardown");
    }
}
