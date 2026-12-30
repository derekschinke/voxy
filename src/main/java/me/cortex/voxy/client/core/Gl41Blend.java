package me.cortex.voxy.client.core;

import org.lwjgl.opengl.ARBDrawBuffersBlend;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL40C;

/** Indexed blending has distinct core and ARB entry points in a 3.3 context. */
final class Gl41Blend {
    private Gl41Blend() {}

    static void equation(int index, int rgb, int alpha) {
        var caps = GL.getCapabilities();
        if (caps.glBlendEquationSeparatei != 0) {
            GL40C.glBlendEquationSeparatei(index, rgb, alpha);
        } else {
            ARBDrawBuffersBlend.glBlendEquationSeparateiARB(index, rgb, alpha);
        }
    }

    static void factors(int index, int src, int dst, int srcAlpha, int dstAlpha) {
        var caps = GL.getCapabilities();
        if (caps.glBlendFuncSeparatei != 0) {
            GL40C.glBlendFuncSeparatei(index, src, dst, srcAlpha, dstAlpha);
        } else {
            ARBDrawBuffersBlend.glBlendFuncSeparateiARB(index, src, dst, srcAlpha, dstAlpha);
        }
    }
}
