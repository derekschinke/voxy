package me.cortex.voxy.client.iris;

public interface IGetVoxyPatchData {
    IrisShaderPatch voxy$getPatchData();
    default net.irisshaders.iris.uniforms.custom.CustomUniforms voxy$getCustomUniforms() { return null; }
}
