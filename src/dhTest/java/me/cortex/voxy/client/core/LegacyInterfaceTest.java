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

import java.util.Arrays;
import java.util.function.Consumer;

public final class LegacyInterfaceTest {
    public static void main(String[] args) throws Exception {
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

    private static void checkBase(MemoryBuffer atlas) {
        for (int i = 0; i < 1536; i++) {
            int face = (i % 48 / 16) * 2 + i / 768;
            if (UnsafeUtil.memGetInt(atlas.address + i * 4L) != 0xff000001 + face) throw new AssertionError(i);
        }
    }
}
