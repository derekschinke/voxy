package me.cortex.voxy.client.core.rendering.util;

import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GLCapabilities;

// These resources belong to the desktop GL render thread. Reject an installed
// non-GL backend before touching LWJGL, including during Vulkan startup.
final class GlStreamContext {
    private GlStreamContext() {}

    static GLCapabilities require(GLCapabilities owner) {
        if (!(AbstractUploadStream.INSTANCE() instanceof UploadStream)
                || !(AbstractDownloadStream.INSTANCE() instanceof DownloadStream)) {
            throw new IllegalStateException("A non-GL transfer backend is active");
        }
        var current = GL.getCapabilities();
        if (!me.cortex.voxy.client.core.gl.DesktopGlSupport.hasDesktopBuffers(current)
                || (owner != null && current != owner)) {
            throw new IllegalStateException("This resource requires its owning desktop GL context");
        }
        return current;
    }
}
