package me.cortex.voxy.client.compat;

import java.io.File;

public interface IFlashbackMeta {
    void setVoxyPath(File path);
    File getVoxyPath();

    default void setVoxyWorldId(String id) {}
    default String getVoxyWorldId() { return null; }

    default void voxy$writeCache(com.google.gson.JsonObject json) {
        json.remove("voxy_storage_path");
        json.remove("voxy_world_id");
        File path = getVoxyPath();
        if (path == null) return;
        json.addProperty("voxy_storage_path", path.getAbsolutePath());
        String id = getVoxyWorldId();
        if (id != null && !id.isBlank()) json.addProperty("voxy_world_id", id);
    }

    default void voxy$readCache(com.google.gson.JsonObject json) {
        setVoxyPath(null);
        setVoxyWorldId(null);
        String path = string(json, "voxy_storage_path");
        if (path == null || path.indexOf(0) >= 0) return;
        setVoxyPath(new File(path));
        setVoxyWorldId(string(json, "voxy_world_id"));
    }

    private static String string(com.google.gson.JsonObject json, String key) {
        var value = json.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) return null;
        var text = value.getAsString();
        return text.isBlank() ? null : text;
    }
}
