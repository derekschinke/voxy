package me.cortex.voxy.common;

import com.google.gson.JsonParser;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;

public final class MixinGateTest {
    public static void check() throws Exception {
        var mods = List.of("minecraft", "sodium", "iris", "nvidium", "flashback", "chunky");
        int checks = 0;
        for (var file : List.of("common.voxy.mixins.json", "client.voxy.mixins.json")) {
            try (var input = MixinGateTest.class.getResourceAsStream("/" + file);
                 var reader = new InputStreamReader(input, StandardCharsets.UTF_8)) {
                var spec = JsonParser.parseReader(reader).getAsJsonObject();
                var prefix = spec.get("package").getAsString();
                for (int bits = 0; bits < (1 << mods.size()); bits++) {
                    int enabled = bits;
                    var plugin = new MixinConfig(mod -> {
                        int index = mods.indexOf(mod);
                        if (index < 0) throw new AssertionError("Unknown mixin owner " + mod);
                        return (enabled & (1 << index)) != 0;
                    });
                    plugin.onLoad(prefix);
                    if (!plugin.shouldApplyMixin("", "unrelated.Target") || !plugin.shouldApplyMixin("", prefix + ".Always"))
                        throw new AssertionError("Unconditional mixin was suppressed");
                    for (var item : spec.getAsJsonArray(spec.has("client") ? "client" : "mixins")) {
                        var name = item.getAsString();
                        int owner = mods.indexOf(name.split("\\.")[0]);
                        boolean expected = owner >= 0 && (bits & (1 << owner)) != 0;
                        if (plugin.shouldApplyMixin("", prefix + "." + name) != expected)
                            throw new AssertionError(name + " in mask " + bits);
                        checks++;
                    }
                }
            }
        }
        if (checks < 48 * 64) throw new AssertionError("Missing mixins");
        System.out.println("PASS " + checks + " mixin selections across 64 dependency masks");
    }
}
