package me.cortex.voxy.common;

import java.net.URLClassLoader;
import java.util.List;

/** Load only the policy anew for every combination. No shared client or game state. */
public final class RenderingPolicyTest {
    private static final List<String> KEYS = List.of("voxy.upstreamRendering", "voxy.upstreamMipLight",
            "voxy.upstreamCutout", "voxy.upstreamAO", "voxy.debugFogUnstretched");
    private static final List<String> METHODS = List.of("upstreamMipLight", "upstreamCutout",
            "upstreamAmbientOcclusion", "unstretchedFog");

    private static void set(String key, String value) {
        if (value == null) System.clearProperty(key);
        else System.setProperty(key, value);
    }

    public static void main(String[] args) throws Exception {
        var original = KEYS.stream().map(System::getProperty).toList();
        var location = RenderingPolicy.class.getProtectionDomain().getCodeSource().getLocation();
        try {
            for (int combination = 0; combination < 243; ++combination) {
                int digits = combination;
                for (String key : KEYS) {
                    set(key, switch (digits % 3) { case 1 -> "true"; case 2 -> "false"; default -> null; });
                    digits /= 3;
                }
                try (var loader = new URLClassLoader(new java.net.URL[]{location}, null)) {
                    var policy = Class.forName(RenderingPolicy.class.getName(), true, loader);
                    if (!Boolean.valueOf(Boolean.getBoolean(KEYS.getFirst())).equals(policy.getMethod("upstreamFluidFaces").invoke(null))) {
                        throw new AssertionError("Unexpected upstream fluid policy at " + combination);
                    }
                    for (int i = 0; i < METHODS.size(); ++i) {
                        String key = KEYS.get(i + 1);
                        boolean expected = Boolean.getBoolean(System.getProperty(key) == null ? KEYS.getFirst() : key);
                        if (!Boolean.valueOf(expected).equals(policy.getMethod(METHODS.get(i)).invoke(null))) {
                            throw new AssertionError("Unexpected policy for " + key + " at " + combination);
                        }
                    }
                }
            }
        } finally {
            for (int i = 0; i < KEYS.size(); ++i) set(KEYS.get(i), original.get(i));
        }
        System.out.println("PASS all 243 rendering policy combinations");
    }
}
