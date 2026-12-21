package me.cortex.voxy.client.core;

import me.cortex.voxy.client.VoxyClient;
import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.model.ColourDepthTextureData;
import me.cortex.voxy.client.core.model.MipGen;
import me.cortex.voxy.client.core.model.bakery.SoftwareModelTextureBakery;
import me.cortex.voxy.client.core.rendering.bounding.StreamedBoundStore;
import me.cortex.voxy.client.core.rendering.hierachical.AsyncNodeManager;
import me.cortex.voxy.client.core.rendering.hierachical.NodeCleaner;
import me.cortex.voxy.client.core.rendering.util.DownloadStream;
import me.cortex.voxy.client.core.rendering.util.UploadStream;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.util.UnsafeUtil;
import me.cortex.voxy.commonImpl.IWorldGetIdentifier;

import me.cortex.voxy.client.core.model.ModelStore;
import me.cortex.voxy.client.core.rendering.section.backend.AbstractSectionRenderer;
import me.cortex.voxy.client.core.rendering.section.backend.mdic.MDICSectionRenderer;
import me.cortex.voxy.client.core.rendering.section.geometry.BasicSectionGeometryData;
import me.cortex.voxy.client.core.rendering.section.geometry.IGeometryData;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

public final class LegacyInterfaceTest {
    public static void main(String[] args) throws Exception {
        checkGlStartupFailure();
        // Look up the original descriptors without initializing the GPU on the test machine.
        long mib = 1L << 20;
        if (RenderResourceReuse.geometryBudget(128*mib, -1, false, "") != 128*mib
                || RenderResourceReuse.geometryBudget(2048*mib, 2048*mib, false, "invalid") != 512*mib
                || RenderResourceReuse.geometryBudget(4096*mib, -1, true, "8192") != 2000*mib
                || RenderResourceReuse.geometryBudget(512*mib, -1, false, Long.toString(Long.MAX_VALUE)) != 512*mib
                || RenderResourceReuse.geometryBudget(4096*mib, -1, false, " 384 ") != 384*mib)
            throw new AssertionError("Unsafe GL geometry budget");
        for (long size : new long[]{128*mib, 256*mib, 512*mib, 2048*mib}) {
            if (me.cortex.voxy.client.core.rendering.hierachical.INodeCleaner.needsEviction(size, 0)
                    || !me.cortex.voxy.client.core.rendering.hierachical.INodeCleaner.needsEviction(size, size - 50_000_000))
                throw new AssertionError("Eviction threshold at " + size);
        }
        VoxyClient.class.getMethod("initVoxyClient");
        StreamedBoundStore.class.getConstructor();
        AsyncNodeManager.class.getMethod("tick", GlBuffer.class, NodeCleaner.class);
        NodeCleaner.class.getMethod("tick", GlBuffer.class);
        MDICSectionRenderer.class.getConstructor(AbstractRenderPipeline.class, ModelStore.class, BasicSectionGeometryData.class);
        AbstractSectionRenderer.class.getDeclaredConstructor(RenderProperties.class, ModelStore.class, IGeometryData.class);
        AbstractSectionRenderer.Factory.class.getMethod("create", AbstractRenderPipeline.class, ModelStore.class, IGeometryData.class);
        AbstractSectionRenderer.FactoryConstructor.class.getMethod("create", AbstractRenderPipeline.class, ModelStore.class, IGeometryData.class);
        var factory = AbstractSectionRenderer.Factory.create(MDICSectionRenderer.class);
        if (factory.clz() != MDICSectionRenderer.class) throw new AssertionError("Legacy overload broke factory lookup");
        SoftwareModelTextureBakery.class.getMethod("setupTexture");
        for (Class<?> callback : new Class<?>[]{DownloadStream.DownloadResultConsumer.class, Consumer.class}) {
            DownloadStream.class.getMethod("download", GlBuffer.class, callback);
            DownloadStream.class.getMethod("download", GlBuffer.class, long.class, long.class, callback);
        }
        var glAlign = UploadStream.class.getMethod("alignUpAlloc", int.class);
        var vkAlign = me.cortex.voxy.client.core.vk.VkUploadStream.class.getMethod("alignUpAlloc", int.class);
        if (!java.lang.reflect.Modifier.isStatic(glAlign.getModifiers()) || glAlign.getReturnType() != int.class
                || java.lang.reflect.Modifier.isStatic(vkAlign.getModifiers()) || vkAlign.getReturnType() != int.class)
            throw new AssertionError("Wrong upload alignment descriptors");
        UploadStream.class.getMethod("uploadTo", GlBuffer.class);
        UploadStream.class.getMethod("upload", GlBuffer.class, long.class, long.class);
        UploadStream.class.getMethod("upload", GlBuffer.class, long.class, MemoryBuffer.class);
        IWorldGetIdentifier legacy = () -> null;
        legacy.voxy$setBiomeSeed(1);
        var faces = new ColourDepthTextureData[6];
        for (int face = 0; face < 6; face++) {
            int[] pixels = new int[256];
            Arrays.fill(pixels, 0xff000001 + face);
            faces[face] = new ColourDepthTextureData(pixels, new int[256], 16, 16);
        }
        var atlas = new MemoryBuffer(6 * 4 * (256 + 64 + 16 + 4));
        try {
            MipGen.putTexturesNoMip(faces, atlas.zero());
            checkBase(atlas);
            if (UnsafeUtil.memGetInt(atlas.address + 6144) != 0) throw new AssertionError("Unexpected mip");
            MipGen.putTextures(false, faces, 0, atlas);
            checkBase(atlas);
            if (UnsafeUtil.memGetInt(atlas.address + 6144) == 0) throw new AssertionError("Missing mip");
        } finally {
            atlas.free();
        }
    }

    private static void checkGlStartupFailure() {
        var events = new ArrayList<String>();
        var startup = new VoxyRenderSystem.GlStartup();
        var fault = new LinkageError("late shader failure");
        var cleanupFault = new IllegalStateException("pipeline cleanup failure");
        try {
            startup.own(() -> events.add("world"));
            var release = startup.own(() -> events.add("store"));
            startup.transferToWorker(release, () -> {
                events.add("worker");
                release.run();
            });
            startup.onStop(() -> events.add("callback"));
            startup.own(() -> events.add("geometry"));
            startup.own(() -> {
                events.add("pipeline");
                throw cleanupFault;
            });
            throw fault;
        } catch (RuntimeException | Error failure) {
            startup.rollback(failure);
            startup.rollback(failure);
            if (failure != fault || !Arrays.equals(failure.getSuppressed(), new Throwable[]{cleanupFault})) {
                throw new AssertionError("Lost startup failure", failure);
            }
        }
        if (!events.equals(List.of("callback", "worker", "store", "pipeline", "geometry", "world"))) {
            throw new AssertionError("GL startup cleanup order or ownership " + events);
        }

        // Fail at every allocation boundary of the section renderer.
        for (int completed = 0; completed <= 10; completed++) {
            var stage = new VoxyRenderSystem.GlStartup();
            var objects = new ArrayList<me.cortex.voxy.common.util.TrackedObject>();
            for (int i = 0; i < completed; i++) {
                objects.add(stage.track(new me.cortex.voxy.common.util.TrackedObject() {
                    public void free() { free0(); }
                }));
            }
            var failure = new IllegalStateException("program did not link");
            stage.rollback(failure);
            stage.rollback(failure);
            if (failure.getSuppressed().length != 0 || objects.stream().anyMatch(o -> !o.isFreed()))
                throw new AssertionError("Partial shader or buffer leak " + completed);
        }
        var early = new VoxyRenderSystem.GlStartup();
        early.own(() -> events.add("unclaimed"));
        early.rollback(new IllegalStateException("worker construction failed"));
        if (!events.getLast().equals("unclaimed")) throw new AssertionError("Leaked unclaimed resource");
    }

    private static void checkBase(MemoryBuffer atlas) {
        for (int i = 0; i < 1536; i++) {
            int face = (i % 48 / 16) * 2 + i / 768;
            if (UnsafeUtil.memGetInt(atlas.address + i * 4L) != 0xff000001 + face) throw new AssertionError(i);
        }
    }
}
