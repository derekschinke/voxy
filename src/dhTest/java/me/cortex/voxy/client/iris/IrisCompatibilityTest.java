package me.cortex.voxy.client.iris;

import com.google.common.collect.ImmutableMap;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.client.mixin.iris.CustomUniformsAccessor;
import net.irisshaders.iris.gl.uniform.UniformUpdateFrequency;
import net.irisshaders.iris.uniforms.custom.CustomUniformFixedInputUniformsHolder;
import net.irisshaders.iris.uniforms.custom.CustomUniforms;
import net.irisshaders.iris.uniforms.custom.cached.FloatCachedUniform;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Arrays;
import java.util.Map;
import java.util.function.IntSupplier;

final class IrisCompatibilityTest {
    private static void check(boolean condition, String name) {
        if (!condition) throw new AssertionError(name);
    }

    static void verify() {
        try {
            var lookup = MethodHandles.publicLookup();
            lookup.findStaticGetter(IrisUtil.class, "SHADER_SUPPORT", boolean.class);
            lookup.findVirtual(CustomUniformsAccessor.class, "getLocationMap", MethodType.methodType(Map.class));
            for (String field : new String[]{"opaqueDrawTargets", "translucentDrawTargets"}) {
                lookup.findGetter(IrisVoxyRenderPipelineData.class, field, int[].class);
                lookup.findGetter(IrisVoxyRenderPipelineData.class, field, IntSupplier[].class);
            }
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("Missing Iris compatibility descriptor", failure);
        }

        var patch = IrisShaderPatch.parse(null, """
                {"version":1, "uniforms":["second","missing","first"],
                 "opaquePatchData":"uniform float includeOnly;",
                 "opaqueDrawBuffers":[0,6], "translucentDrawBuffers":[16]}
                """, ignored -> null);

        int[] names = {13, 17, 19};
        var data = new IrisVoxyRenderPipelineData(patch, new IntSupplier[]{() -> names[0], () -> names[1]},
                new IntSupplier[]{() -> {
                    if (names[2] < 0) throw new IllegalStateException("failed resize");
                    return names[2];
                }}, null, null, null, null);
        int[] firstPass = data.opaqueDrawTargets, secondPass = data.translucentDrawTargets;
        check(Arrays.equals(firstPass, new int[]{13, 17}) && secondPass[0] == 19, "initial draw targets");
        names[0] = 19;
        names[2] = 13;
        data.refreshDrawTargets();
        check(firstPass[0] == 19 && firstPass[1] == 17 && secondPass[0] == 13, "reused texture names");
        names[2] = -1;
        try {
            data.refreshDrawTargets();
            throw new AssertionError("Missing target failure");
        } catch (IllegalStateException expected) {
            check(Arrays.equals(firstPass, new int[2]) && secondPass[0] == 0, "stale target after failure");
        }
        names[2] = 29;
        data.refreshDrawTargets();
        check(firstPass[0] == 19 && secondPass[0] == 29, "target recovery");
        data.clearDrawTargets();
        check(Arrays.equals(firstPass, new int[2]) && secondPass[0] == 0, "released targets");

        var first = uniform("first");
        var second = uniform("second");
        var include = uniform("includeOnly");
        var unused = uniform("unused");
        var uniforms = new CustomUniforms.Builder().build(new CustomUniformFixedInputUniformsHolder(
                ImmutableMap.of("first", first, "second", second, "includeOnly", include, "unused", unused)));
        var locations = PackUniforms.retainLocations(uniforms, patch);
        check(locations.size() == 2 && locations.getInt(first) == 2 && locations.containsKey(second)
                && locations.getInt(second) == 0, "declared indices with gap and reversed input order");
        uniforms.optimise();
        var retained = uniforms.frameUniforms();
        check(retained.contains(first) && retained.contains(second) && retained.contains(include)
                && !retained.contains(unused), "retained include-only binding");
        System.out.println("PASS Iris legacy and supplier field descriptors, resize, failure recovery and patch locations");
    }

    private static FloatCachedUniform uniform(String name) {
        return new FloatCachedUniform(name, UniformUpdateFrequency.PER_FRAME, () -> 0f);
    }
}
