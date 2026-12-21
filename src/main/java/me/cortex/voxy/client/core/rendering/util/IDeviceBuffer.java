package me.cortex.voxy.client.core.rendering.util;

//Backend-neutral handle to a GPU buffer. GlBuffer implements this on the
// OpenGL path; VkBuffer on the pure-Vulkan (host) path. The shared CPU-side
// logic (node manager, geometry managers, upload/download streams) traffics
// exclusively in this type so it runs unmodified on both backends; backend-
// specific code casts to its concrete type.
public interface IDeviceBuffer {
    long sizeBytes();

    /** Check before narrowing to the staging arena's int size or forming a native address. */
    static int transferSize(long capacity, long offset, long size) {
        if (offset < 0 || size <= 0 || size > Integer.MAX_VALUE || size > capacity || offset > capacity - size) {
            throw new IllegalArgumentException("Invalid device transfer " + offset + " + " + size + " of " + capacity);
        }
        return (int) size;
    }

    void free();
}
