package me.cortex.voxy.client.core.vk.render;

import me.cortex.voxy.common.Logger;

import java.util.EnumSet;
import java.util.Locale;

/**
 * One switch that paints every Voxy draw path a flat colour of its own, so a single
 * frame says which path draws a surface.
 *
 * <p>-Dvoxy.debugPassTint=opaque,translucent,temporal,ssao,hole (or "all").
 * The older -Dvoxy.debugOpaqueTint and -Dvoxy.debugTranslucentTint still work and
 * feed the same set. Every path is off by default.
 *
 * <p>-Dvoxy.debugTintOnly=&lt;pass&gt; paints that one path and leaves every other
 * path its normal colour. Use it instead of "all": the SSAO pass repaints every
 * shaded quad red and every pixel Voxy left empty red too, so with several tints
 * on at once the frame only shows the last one.
 *
 * <p>The colours: opaque green, translucent magenta, temporal yellow, ssao red,
 * hole cyan, blue and orange. "hole" paints the pixels Voxy shows nothing at: cyan
 * where Voxy's depth is 0.0, blue where it is 1.0, and orange where Voxy has a
 * depth but its colour has alpha 0. Without the tint those pixels come from
 * Minecraft's own frame.
 */
public final class VoxyDebugPassTint {
    public enum Pass {
        OPAQUE("opaque", 0, 255, 0),
        TRANSLUCENT("translucent", 255, 0, 255),
        TEMPORAL("temporal", 255, 255, 0),
        SSAO("ssao", 255, 0, 0),
        HOLE("hole", 0, 255, 255);

        public final String id;
        public final int r, g, b;

        Pass(String id, int r, int g, int b) {
            this.id = id;
            this.r = r;
            this.g = g;
            this.b = b;
        }

        /** GLSL literal for the colour, e.g. "255.0, 0.0, 255.0". */
        public String glsl() {
            return this.r + ".0, " + this.g + ".0, " + this.b + ".0";
        }

        public String csv() {
            return this.r + "," + this.g + "," + this.b;
        }
    }

    private static final EnumSet<Pass> ENABLED = parse();
    private static final EnumSet<Pass> PAINTED = EnumSet.noneOf(Pass.class);

    private static EnumSet<Pass> parse() {
        EnumSet<Pass> set = EnumSet.noneOf(Pass.class);
        String value = System.getProperty("voxy.debugPassTint");
        if (value != null) {
            for (String raw : value.split(",")) {
                String id = raw.trim().toLowerCase(Locale.ROOT);
                if (id.isEmpty()) continue;
                if (id.equals("all")) {
                    set.addAll(EnumSet.allOf(Pass.class));
                    continue;
                }
                boolean known = false;
                for (Pass pass : Pass.values()) {
                    if (pass.id.equals(id)) {
                        set.add(pass);
                        known = true;
                    }
                }
                if (!known) {
                    Logger.warn("Voxy debug: unknown pass '" + id + "' in voxy.debugPassTint, wanted one of "
                            + "opaque, translucent, temporal, ssao, hole, all");
                }
            }
        }
        //The two older switches keep working and mean the same passes.
        if (Boolean.getBoolean("voxy.debugOpaqueTint")) set.add(Pass.OPAQUE);
        if (System.getProperty("voxy.debugTranslucentTint") != null) set.add(Pass.TRANSLUCENT);

        //One pass only: it replaces whatever voxy.debugPassTint asked for, so one
        //frame answers "does this path draw that surface" without the other tints
        //covering the colour.
        String only = System.getProperty("voxy.debugTintOnly");
        if (only != null) {
            Pass chosen = null;
            for (Pass pass : Pass.values()) {
                if (pass.id.equals(only.trim().toLowerCase(Locale.ROOT))) chosen = pass;
            }
            if (chosen == null) {
                Logger.warn("Voxy debug: unknown pass '" + only + "' in voxy.debugTintOnly, wanted one of "
                        + "opaque, translucent, temporal, ssao, hole");
            } else {
                set = EnumSet.of(chosen);
            }
        }
        return set;
    }

    public static boolean enabled(Pass pass) {
        return ENABLED.contains(pass);
    }

    /** Logs one named line the first time a tinted pass is built, once per pass. */
    public static void painted(Pass pass) {
        if (!enabled(pass) || !PAINTED.add(pass)) return;
        Logger.info("Voxy debug: pass " + pass.id + " painted " + pass.csv());
    }

    public static String describe() {
        StringBuilder sb = new StringBuilder();
        for (Pass pass : ENABLED) {
            if (sb.length() != 0) sb.append(' ');
            sb.append(pass.id).append('=').append(pass.csv());
        }
        return sb.toString();
    }

    static {
        if (!ENABLED.isEmpty()) {
            Logger.info("Voxy debug: pass tints " + describe());
        }
    }

    private VoxyDebugPassTint() {
    }
}
