package me.cortex.voxy.client.iris;

import me.cortex.voxy.client.VoxyClient;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.Gl41VoxyFrame;
import me.cortex.voxy.client.core.IVoxyRenderSystemHolder;
import me.cortex.voxy.client.core.RenderProperties;
import net.irisshaders.iris.gl.uniform.UniformHolder;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector4f;

import java.util.function.Supplier;

import static net.irisshaders.iris.gl.uniform.UniformUpdateFrequency.PER_FRAME;

public class VoxyUniforms {
    public static Matrix4f getViewProjection() {
        if (VulkanVoxyFrame.enabled() || VoxyClient.usesGl41()) return getProjection().mul(getModelView());
        var vrs = IVoxyRenderSystemHolder.getNullable();
        if (vrs == null) {
            return new Matrix4f();
        }
        var view = vrs.getViewport();
        if (view == null || view.MVP == null) return new Matrix4f();
        return toPackProjection(view.properties, new Matrix4f(view.MVP));
    }

    public static Matrix4f getModelView() {
        if (VoxyClient.usesGl41()) return new Matrix4f(Gl41VoxyFrame.modelView());
        if (VulkanVoxyFrame.enabled()) return new Matrix4f(VulkanVoxyFrame.matrices().modelView());
        var vrs = IVoxyRenderSystemHolder.getNullable();
        if (vrs == null) {
            return new Matrix4f();
        }
        var view = vrs.getViewport();
        return view == null || view.modelView == null ? new Matrix4f() : new Matrix4f(view.modelView);
    }

    public static Matrix4f getProjection() {
        if (VoxyClient.usesGl41()) return new Matrix4f(Gl41VoxyFrame.projection());
        if (VulkanVoxyFrame.enabled()) return new Matrix4f(VulkanVoxyFrame.matrices().projection());
        var vrs = IVoxyRenderSystemHolder.getNullable();
        if (vrs == null) {
            return new Matrix4f();
        }
        var view = vrs.getViewport();
        if (view == null) return new Matrix4f();
        var mat = view.projection;
        if (mat == null) {
            return new Matrix4f();
        }
        return toPackProjection(view.properties, new Matrix4f(mat));
    }

    /** Convert the writable native projection to forward, minus-one-to-one pack clip depth. */
    public static Matrix4f toPackProjection(RenderProperties props, Matrix4f in) {
        if (!props.isReverseZ() && !props.isZero2One()) return in;
        var row = in.getRow(2, new Vector4f());
        if (props.isZero2One()) row.mul(2.0f).sub(in.getRow(3, new Vector4f()));
        if (props.isReverseZ()) row.negate();
        return in.setRow(2, row);
    }

    public static void addUniforms(UniformHolder uniforms) {
        uniforms
                .uniform1i(PER_FRAME, "vxRenderDistance", () -> Math.round(VoxyConfig.CONFIG.renderSections() * 32))
                .uniform1f(PER_FRAME, "vxFarPlane", ()->{
                    if (VoxyClient.usesGl41()) return Gl41VoxyFrame.farPlane();
                    if (VulkanVoxyFrame.enabled()) return VulkanVoxyFrame.matrices().far();
                    var vrs = IVoxyRenderSystemHolder.getNullable();
                    if (vrs == null) {
                        return 48000.0f;
                    }
                    var view = vrs.getViewport();
                    if (view == null) {
                        return 48000.0f;
                    }
                    return view.farPlane;
                })
                .uniform1f(PER_FRAME, "vxNearPlane", ()->{
                    if (VoxyClient.usesGl41()) return Gl41VoxyFrame.nearPlane();
                    if (VulkanVoxyFrame.enabled()) return VulkanVoxyFrame.matrices().near();
                    var vrs = IVoxyRenderSystemHolder.getNullable();
                    if (vrs == null) {
                        return 16.0f;
                    }
                    var view = vrs.getViewport();
                    if (view == null) {
                        return 16.0f;
                    }
                    return view.nearPlane;
                })
                .uniformMatrix(PER_FRAME, "vxViewProj", VoxyUniforms::getViewProjection)
                .uniformMatrix(PER_FRAME, "vxViewProjInv", new Inverted(VoxyUniforms::getViewProjection))
                .uniformMatrix(PER_FRAME, "vxViewProjPrev", new PreviousMat(VoxyUniforms::getViewProjection))
                .uniformMatrix(PER_FRAME, "vxModelView", VoxyUniforms::getModelView)
                .uniformMatrix(PER_FRAME, "vxModelViewInv", new Inverted(VoxyUniforms::getModelView))
                .uniformMatrix(PER_FRAME, "vxModelViewPrev", new PreviousMat(VoxyUniforms::getModelView))
                .uniformMatrix(PER_FRAME, "vxProj", VoxyUniforms::getProjection)
                .uniformMatrix(PER_FRAME, "vxProjInv", new Inverted(VoxyUniforms::getProjection))
                .uniformMatrix(PER_FRAME, "vxProjPrev", new PreviousMat(VoxyUniforms::getProjection));

        /*
        if (IrisShaderPatch.IMPERSONATE_DISTANT_HORIZONS) {
            uniforms
                    .uniform1f(PER_FRAME, "dhNearPlane", ()->16)//Presently hardcoded in voxy
                    .uniform1f(PER_FRAME, "dhFarPlane", ()->16*3000)//Presently hardcoded in voxy

                    .uniform1i(PER_FRAME, "dhRenderDistance", ()->Math.round(VoxyConfig.CONFIG.sectionRenderDistance*32*16))//In blocks
                    .uniformMatrix(PER_FRAME, "dhProjection", VoxyUniforms::getProjection)
                    .uniformMatrix(PER_FRAME, "dhProjectionInverse", new Inverted(VoxyUniforms::getProjection))
                    .uniformMatrix(PER_FRAME, "dhPreviousProjection", new PreviousMat(VoxyUniforms::getProjection));
        }*/
    }




    private record Inverted(Supplier<Matrix4fc> parent) implements Supplier<Matrix4fc> {
        private Inverted(Supplier<Matrix4fc> parent) {
            this.parent = parent;
        }

        public Matrix4fc get() {
            Matrix4f copy = new Matrix4f(this.parent.get());
            copy.invert();
            return copy;
        }

        public Supplier<Matrix4fc> parent() {
            return this.parent;
        }
    }

    static final class PreviousMat implements Supplier<Matrix4fc> {
        private final Supplier<Matrix4fc> parent;
        private final java.util.IdentityHashMap<Object, Matrix4f> previous = new java.util.IdentityHashMap<>();

        PreviousMat(Supplier<Matrix4fc> parent) {
            this.parent = parent;
        }

        public Matrix4fc get() {
            return get(Gl41VoxyFrame.currentEye());
        }

        Matrix4fc get(Object eye) {
            var current = new Matrix4f(this.parent.get());
            var old = previous.put(eye, current);
            // A new pipeline has no camera history. Identity would create a false first-frame motion vector.
            return old == null ? new Matrix4f(current) : old;
        }
    }
}
