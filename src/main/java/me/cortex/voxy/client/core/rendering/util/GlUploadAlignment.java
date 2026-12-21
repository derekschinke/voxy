package me.cortex.voxy.client.core.rendering.util;

import me.cortex.voxy.client.core.gl.Capabilities;

// A field inherited from an interface retains the original GETSTATIC owner
// lookup. With no default methods, this interface initializes only when the
// GL-only constant is actually read, never when UploadStream.INSTANCE loads.
public interface GlUploadAlignment {
    int BASE_ALLOCATION_ALIGNEMENT = Math.max(Capabilities.INSTANCE.ssboBindingAlignment, 16);
}
