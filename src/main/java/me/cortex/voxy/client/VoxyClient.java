package me.cortex.voxy.client;

import com.mojang.renderpearl.api.device.GpuDevice;
import me.cortex.voxy.client.core.backend.VoxyGraphicsBackend;
import me.cortex.voxy.client.core.gl.Capabilities;
import me.cortex.voxy.client.core.gl.DesktopGlSupport;
import me.cortex.voxy.client.core.vk.VulkanBackend;
import me.cortex.voxy.client.core.rendering.util.SharedIndexBuffer;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.commonImpl.VoxyCommon;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;

import java.nio.channels.FileChannel;
import java.io.IOException;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;

public class VoxyClient implements ClientModInitializer {
    private static final Set<String> FREX = ConcurrentHashMap.newKeySet();
    private static FileLock EXCLUSIVE_LOCK;
    private static boolean useGl41;

    public static boolean usesGl41() {
        return useGl41;
    }
    /** Logs the git commit baked into the jar, so a log names the build it ran. */
    private static void logBuild() {
        String sha = null;
        try {
            var container = FabricLoader.getInstance().getModContainer("voxy");
            if (container.isPresent() && container.get().getMetadata().containsCustomValue("commit")) {
                sha = container.get().getMetadata().getCustomValue("commit").getAsString();
            }
        } catch (Exception ignored) {
            //a log line must never break the client
        }
        if (sha == null || sha.isBlank()) sha = "unknown";
        if (sha.length() > 7) sha = sha.substring(0, 7);
        Logger.info("Voxy build: " + sha);
    }

    /** For callers running after Minecraft has installed the render device. */
    public static void initVoxyClient() {
        initVoxyClient(com.mojang.blaze3d.systems.RenderSystem.getDevice());
    }

    public static void initVoxyClient(GpuDevice device) {
        // A legacy integration can invoke this again after the RenderSystem mixin.
        if (VoxyCommon.isAvailable()) return;
        logBuild();
        VoxyGraphicsBackend.initialize(device);
        useGl41 = false;

        if (VoxyGraphicsBackend.current() == VoxyGraphicsBackend.VULKAN) {
            //Minecraft has already created its Vulkan device at this point, so the host adapter is
            //registered here as well as from MixinVulkanDevice (whichever runs first wins).
            if (me.cortex.voxy.client.core.vk.MinecraftVkHost.get() == null) {
                //RenderSystem hands out the RenderPearl frontend device; the Vulkan device is the
                //backend it wraps.
                var backend = device instanceof com.mojang.renderpearl.frontend.FrontendGpuDevice frontend
                        ? ((me.cortex.voxy.client.mixin.minecraft.MixinFrontendGpuDevice) frontend).voxy$getBackend()
                        : null;
                if (backend instanceof com.mojang.renderpearl.backend.vulkan.VulkanDevice vkDevice) {
                    me.cortex.voxy.client.core.vk.MinecraftVkHost.register(
                            new me.cortex.voxy.client.core.vk.MinecraftVkHostAdapter(vkDevice));
                    var physical = vkDevice.vkDevice().getPhysicalDevice();
                    me.cortex.voxy.client.core.vk.VkDeviceProbe.log(physical, vkDevice.vkDevice());
                    VoxyGraphicsBackend.setVulkanUnavailableReason(
                            me.cortex.voxy.client.core.vk.VkDeviceProbe.missingCapabilities(physical, vkDevice.vkDevice()));
                    Logger.info("Voxy: adopted Minecraft's Vulkan device at renderer init");
                }
            }
            //There is no OpenGL context while Minecraft renders through Vulkan, so the GL
            //capability probe and every GL class must stay untouched.
            boolean supported = VulkanBackend.shouldUseVulkan();
            VoxyGraphicsBackend.resolveRenderer(VoxyGraphicsBackend.RendererMode.NATIVE, supported);
            if (!supported) {
                Logger.error("Voxy is unsupported on your system. Minecraft runs on Vulkan and the Voxy Vulkan backend could not be used (" + VulkanBackend.statusLine() + ")");
                return;
            }
            if (Boolean.getBoolean("voxy.exclusiveLock") && !acquireExclusiveLock()) {
                VoxyGraphicsBackend.resolveRenderer(VoxyGraphicsBackend.RendererMode.NATIVE, false);
                return;
            }
            VoxyCommon.setInstanceFactory(VoxyClientInstance::new);
            Logger.info("Voxy initialised on the Vulkan backend (" + VulkanBackend.statusLine() + ")");
            return;
        }

        if (VoxyGraphicsBackend.current() != VoxyGraphicsBackend.OPENGL) {
            Logger.warn("Voxy cannot initialize this graphics backend: " + device.getDeviceInfo().backendName());
            return;
        }
        // The compute probe itself uses OpenGL 4.3 entry points. Select the CPU renderer first.
        var gl = org.lwjgl.opengl.GL.getCapabilities();
        boolean desktop = DesktopGlSupport.canCompileDesktopShaders(gl)
                && (gl.OpenGL46 || (gl.GL_ARB_shader_draw_parameters && gl.glMultiDrawElementsIndirectCountARB != 0));
        if (!gl.OpenGL41 && !desktop) {
            Logger.warn("Voxy requires OpenGL 4.1 or newer");
            return;
        }
        // The compute path uses 4.5 direct state access and the counted indirect draw entry point.
        // On GLSL 4.50 it also requires the ARB form of gl_BaseInstance.
        if (!desktop || Boolean.getBoolean("voxy.gl41")) {
            if (!gl.OpenGL41 && (!gl.GL_ARB_draw_buffers_blend
                    || gl.glProgramUniform1i == 0 || gl.glScissorIndexed == 0)) {
                Logger.warn("CPU terrain requires indexed blending, program uniforms and viewport arrays");
                return;
            }
            if (Boolean.getBoolean("voxy.exclusiveLock") && !acquireExclusiveLock()) return;
            useGl41 = true;
            VoxyGraphicsBackend.resolveRenderer(VoxyGraphicsBackend.RendererMode.NATIVE, true);
            VoxyCommon.setInstanceFactory(VoxyClientInstance::new);
            Logger.info("Voxy initialised on OpenGL 4.1 with CPU terrain meshing");
            return;
        }

        Capabilities.init();//Ensure clinit is called

        if (Capabilities.INSTANCE.hasBrokenDepthSampler) {
            Logger.error("AMD broken depth sampler detected, voxy does not work correctly and has been disabled, this will hopefully be fixed in the future");
        }

        boolean systemSupported = Capabilities.INSTANCE.compute && Capabilities.INSTANCE.indirectParameters && !Capabilities.INSTANCE.hasBrokenDepthSampler;
        if (!Capabilities.INSTANCE.compute || !Capabilities.INSTANCE.indirectParameters) {
            Logger.warn("Voxy disabled on OpenGL. The driver must support compute shaders and indirect draw counts. "
                    + "Try Minecraft's Vulkan backend.");
        }

        if (systemSupported && Boolean.getBoolean("voxy.exclusiveLock")) {
            systemSupported = acquireExclusiveLock();
        }

        VoxyGraphicsBackend.resolveRenderer(VoxyGraphicsBackend.RendererMode.NATIVE, systemSupported);
        if (systemSupported) {

            SharedIndexBuffer.INSTANCE().id();

            VoxyCommon.setInstanceFactory(VoxyClientInstance::new);

            if (!Capabilities.INSTANCE.subgroup) {
                Logger.warn("GPU does not support subgroup operations, expect some performance degradation");
            }

        }
    }

    @Override
    public void onInitializeClient() {
        //Fabric API closes the client registries when Minecraft's constructor returns, and
        //client initialisers run inside that constructor, so the F3 entries register here.
        DebugEntries.init();

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            if (VoxyCommon.isAvailable()) {
                dispatcher.register(VoxyCommands.register());
            }
            //Test hook: /voxyresize <w> <h> changes the window size in place, which
            //is the only way to exercise Voxy's resize path on a Wayland session
            //where no external tool can resize the surface. Off by default.
            if (Boolean.getBoolean("voxy.debug")) {
                dispatcher.register(net.fabricmc.fabric.api.client.command.v2.ClientCommands.literal("voxyresize")
                        .then(net.fabricmc.fabric.api.client.command.v2.ClientCommands
                                .argument("w", com.mojang.brigadier.arguments.IntegerArgumentType.integer(64, 8192))
                                .then(net.fabricmc.fabric.api.client.command.v2.ClientCommands
                                        .argument("h", com.mojang.brigadier.arguments.IntegerArgumentType.integer(64, 8192))
                                        .executes(context -> {
                                            int width = com.mojang.brigadier.arguments.IntegerArgumentType.getInteger(context, "w");
                                            int height = com.mojang.brigadier.arguments.IntegerArgumentType.getInteger(context, "h");
                                            Minecraft.getInstance().getWindow().setWindowed(width, height);
                                            me.cortex.voxy.common.Logger.info("Voxy debug: window resized to " + width + "x" + height);
                                            return 1;
                                        }))));
                dispatcher.register(net.fabricmc.fabric.api.client.command.v2.ClientCommands.literal("voxyleave")
                        .executes(context -> {
                            me.cortex.voxy.common.Logger.info("Voxy debug: leaving the world");
                            var mc = Minecraft.getInstance();
                            //disconnectWithSavingScreen() shows a progress screen and waits on the
                            //integrated server, which never completes when it is called from a
                            //command; disconnect() does the same teardown and saves through halt().
                            mc.execute(() -> {
                                if (mc.level == null) return;
                                mc.disconnect(new net.minecraft.client.gui.screens.TitleScreen(), false, false);
                            });
                            return 1;
                        }));
            }
        });

        FabricLoader.getInstance()
                .getEntrypoints("frex_flawless_frames", Consumer.class)
                .forEach(api -> ((Consumer<Function<String,Consumer<Boolean>>>)api).accept(name->active->{if (active) {
                    FREX.add(name);
                } else {
                    FREX.remove(name);
                }}));
    }

    public static boolean isFrexActive() {
        return !FREX.isEmpty();
    }

    public static int getOcclusionDebugState() {
        return 0;
    }

    public static boolean disableSodiumChunkRender() {
        return false;// getOcclusionDebugState() != 0;
    }

    private static boolean acquireExclusiveLock() {
        return acquireExclusiveLock(Minecraft.getInstance().gameDirectory.toPath());
    }

    // This process owns the lock across session changes. Never block the game startup
    // thread while another client is running, or truncate the other client's file.
    static synchronized boolean acquireExclusiveLock(Path gameDirectory) {
        if (EXCLUSIVE_LOCK != null && EXCLUSIVE_LOCK.isValid()) return true;
        try {
            var directory = Files.createDirectories(gameDirectory.resolve(".voxy"));
            var channel = FileChannel.open(directory.resolve("voxy.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            try {
                EXCLUSIVE_LOCK = channel.tryLock();
                if (EXCLUSIVE_LOCK != null) return true;
                Logger.error("Another client holds the Voxy lock in " + directory + ". Voxy will be disabled.");
            } finally {
                if (EXCLUSIVE_LOCK == null || EXCLUSIVE_LOCK.channel() != channel) channel.close();
            }
        } catch (OverlappingFileLockException | IOException e) {
            Logger.error("Cannot acquire Voxy lock. Voxy will be disabled.", e);
        }
        return false;
    }
}
