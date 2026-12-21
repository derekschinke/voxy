package me.cortex.voxy.client.core;

import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.model.IModelStore;
import me.cortex.voxy.client.core.model.ModelBakerySubsystem;
import me.cortex.voxy.client.core.model.ModelStore;
import me.cortex.voxy.client.core.rendering.IRenderList;
import me.cortex.voxy.client.core.rendering.Viewport;
import me.cortex.voxy.client.core.rendering.bounding.ColumnStreamedBoundStore;
import me.cortex.voxy.client.core.rendering.bounding.IBoundStore;
import me.cortex.voxy.client.core.rendering.bounding.StreamedBoundStore;
import me.cortex.voxy.client.core.rendering.section.backend.AbstractSectionRenderer;
import me.cortex.voxy.client.core.rendering.util.IDeviceBuffer;
import me.cortex.voxy.client.core.vk.VkBuffer;
import me.cortex.voxy.client.core.vk.render.VkViewport;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/** Exact JVM signatures for callers compiled against either Voxy version. No native context required. */
public final class LegacyGlAccessTest {
    public static void main(String[] args) throws Exception {
        verify();
    }

    public static void verify() throws Exception {
        var lookup = MethodHandles.publicLookup();
        for (Class<?> owner : new Class<?>[]{IBoundStore.class, StreamedBoundStore.class, ColumnStreamedBoundStore.class}) {
            lookup.findVirtual(owner, "getBuffer", MethodType.methodType(GlBuffer.class));
            lookup.findVirtual(owner, "getBuffer", MethodType.methodType(IDeviceBuffer.class));
        }
        for (Class<?> list : new Class<?>[]{GlBuffer.class, IRenderList.class}) {
            lookup.findVirtual(Viewport.class, "getRenderList", MethodType.methodType(list));
        }
        lookup.findVirtual(VkViewport.class, "getDeviceRenderList", MethodType.methodType(VkBuffer.class));
        var renderer = MethodHandles.privateLookupIn(AbstractSectionRenderer.class, MethodHandles.lookup());
        for (Class<?> store : new Class<?>[]{ModelStore.class, IModelStore.class}) {
            lookup.findVirtual(ModelBakerySubsystem.class, "getStore", MethodType.methodType(store));
            renderer.findGetter(AbstractSectionRenderer.class, "modelStore", store);
        }

        var columns = new ColumnStreamedBoundStore(bytes -> { throw new AssertionError("Eager allocation"); });
        if (columns.getBuffer() != null || columns.getDeviceBuffer() != null) {
            throw new AssertionError("Storage before first column upload");
        }
        var buffer = new IDeviceBuffer() {
            int frees;
            public long sizeBytes() { return 32768; }
            public void free() { frees++; }
        };
        IBoundStore store = new StreamedBoundStore(bytes -> buffer);
        try {
            if (store.getDeviceBuffer() != buffer) throw new AssertionError("Lost native buffer");
            try {
                store.getBuffer();
                throw new AssertionError("Non-GL resource exposed through the GL accessor");
            } catch (UnsupportedOperationException expected) {
                if (store.getDeviceBuffer() != buffer) throw new AssertionError("Native resource changed");
            }
        } finally {
            store.free();
        }
        if (buffer.frees != 1) throw new AssertionError("Wrong native buffer ownership");
        System.out.println("PASS six original GL descriptors, portable descriptors and backend separation");
    }
}
