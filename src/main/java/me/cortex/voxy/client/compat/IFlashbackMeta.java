package me.cortex.voxy.client.compat;

import java.io.File;

public interface IFlashbackMeta {
    void setVoxyPath(File path);
    File getVoxyPath();

    default void setVoxyWorldId(String id) {}
    default String getVoxyWorldId() { return null; }
    default void setVoxyReportScope(String scope) {}
    default String getVoxyReportScope() { return null; }
    default void setVoxyBiomeSeed(Long seed) {}
    default Long getVoxyBiomeSeed() { return null; }
    default void setVoxyDimensionPath(boolean enabled) {}
    default boolean getVoxyDimensionPath() { return false; }

    default void voxy$writeCache(com.google.gson.JsonObject json) {
        json.remove("voxy_storage_path");
        json.remove("voxy_world_id");
        json.remove("voxy_report_scope");
        json.remove("voxy_biome_seed");
        json.remove("voxy_dimension_path");
        File path = getVoxyPath();
        if (path == null) return;
        json.addProperty("voxy_storage_path", path.getAbsolutePath());
        if (getVoxyDimensionPath()) {
            json.addProperty("voxy_dimension_path", true);
            return;
        }
        String id = getVoxyWorldId();
        if (id != null && !id.isBlank()) json.addProperty("voxy_world_id", id);
        String scope = getVoxyReportScope();
        if (scope != null) json.addProperty("voxy_report_scope", scope);
        // Store a decimal string to preserve every bit, including through JSON editors.
        else if ((id == null || id.isBlank()) && getVoxyBiomeSeed() != null)
            json.addProperty("voxy_biome_seed", getVoxyBiomeSeed().toString());
    }

    default void voxy$readCache(com.google.gson.JsonObject json) {
        setVoxyPath(null);
        setVoxyWorldId(null);
        setVoxyReportScope(null);
        setVoxyBiomeSeed(null);
        setVoxyDimensionPath(false);
        String scope = string(json, "voxy_report_scope");
        if (json.has("voxy_report_scope") && (scope == null || !scope.matches("[0-9a-f]{64}"))) return;
        String path = string(json, "voxy_storage_path");
        if (path == null || path.indexOf(0) >= 0) return;
        String id = string(json, "voxy_world_id");
        if (json.has("voxy_world_id") && id == null) return;
        Long seed = null;
        if (json.has("voxy_biome_seed")) {
            String text = string(json, "voxy_biome_seed");
            if (id != null || scope != null || text == null) return;
            try {
                seed = Long.valueOf(text);
            } catch (NumberFormatException invalidSeed) {
                return;
            }
        }
        if (json.has("voxy_dimension_path")) {
            var flag = json.get("voxy_dimension_path");
            if (id != null || scope != null || seed != null || !flag.isJsonPrimitive()
                    || !flag.getAsJsonPrimitive().isBoolean() || !flag.getAsBoolean()) return;
            setVoxyDimensionPath(true);
        }
        setVoxyPath(new File(path));
        setVoxyWorldId(id);
        setVoxyReportScope(scope);
        setVoxyBiomeSeed(seed);
    }

    private static String string(com.google.gson.JsonObject json, String key) {
        var value = json.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) return null;
        var text = value.getAsString();
        return text.isBlank() ? null : text;
    }
}
