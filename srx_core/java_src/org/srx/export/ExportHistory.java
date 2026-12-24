package org.srx.export;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

import static org.srx.export.ExportRegistry.*;

final class ExportHistory {
    private static final int BATCH = 256;

    private static File directory(ExportRegistry registry) {
        return new File(registry.state.getPath() + ".history");
    }

    private static String bucket(String path) {
        return Integer.toHexString(path.hashCode() & 15);
    }

    static int updated(JSONObject issued) {
        int count = 0;
        for (Iterator<String> it = issued.keys(); it.hasNext();) {
            JSONObject copy = issued.optJSONObject(it.next());
            if (copy != null && copy.optBoolean("updated")) count++;
        }
        return count;
    }

    private static JSONObject load(File dir, JSONObject entry) throws Exception {
        String hash = entry.getString("hash");
        if (!hash.matches("[0-9a-f]{64}")) throw new IOException("history_key");
        byte[] data = read(new File(dir, hash));
        if (!hash.equals(digest(data))) throw new IOException("history_changed");
        return decode(data);
    }

    // 先写不可变分片，主账本原子切换后，下一轮才回收不再引用的分片。
    private static void store(File dir, JSONObject index, String key, JSONObject items) throws Exception {
        if (items.length() == 0) {
            index.remove(key);
            return;
        }
        byte[] data = encode(items, true);
        String hash = digest(data);
        save(new File(dir, hash), data);
        index.put(key, new JSONObject().put("hash", hash).put("count", items.length())
                .put("updated", updated(items)));
    }

    private static void prune(File dir, JSONObject index) throws Exception {
        if (!dir.exists()) return;
        Set<String> keep = new HashSet<>();
        for (Iterator<String> it = index.keys(); it.hasNext();) {
            keep.add(index.getJSONObject(it.next()).getString("hash"));
        }
        File[] parts = dir.listFiles();
        if (parts == null) throw new IOException("history_directory");
        for (File part : parts) {
            String name = part.getName();
            if (name.matches("[0-9a-f]{64}|txn[0-9]+[.]tmp") && !keep.contains(name)) {
                Files.deleteIfExists(part.toPath());
            }
        }
        if (keep.isEmpty()) Files.deleteIfExists(dir.toPath());
    }

    static void clear(ExportRegistry registry) throws Exception {
        prune(directory(registry), new JSONObject());
    }

    static boolean reconcile(ExportRegistry registry, JSONObject ledger, JSONArray inventory) throws Exception {
        JSONObject issued = ledger.getJSONObject("issued");
        JSONObject index = ledger.has("history") ? ledger.getJSONObject("history") : new JSONObject();
        File dir = directory(registry);
        prune(dir, index);
        if (index.length() == 0 && issued.length() < BATCH) return false;

        Set<String> absent = new HashSet<>();
        issued.keys().forEachRemaining(absent::add);
        Map<String, Set<String>> paths = new HashMap<>();
        for (int i = 0; i < inventory.length(); i++) {
            JSONObject file = inventory.getJSONObject(i);
            String path = file.getString("path");
            if (absent.remove(path) || file.getLong("modified") <= ledger.getLong("enabled")) continue;
            String key = bucket(path);
            if (index.has(key)) paths.computeIfAbsent(key, k -> new HashSet<>()).add(path);
        }
        if (absent.size() >= BATCH) {
            for (String path : absent) paths.computeIfAbsent(bucket(path), k -> new HashSet<>()).add(path);
        }
        boolean changed = false;
        for (Map.Entry<String, Set<String>> group : paths.entrySet()) {
            String key = group.getKey();
            JSONObject items = index.has(key) ? load(dir, index.getJSONObject(key)) : new JSONObject();
            boolean dirty = false;
            for (String path : group.getValue()) {
                if (absent.contains(path)) {
                    Object copy = issued.remove(path);
                    if (copy instanceof JSONObject) ((JSONObject) copy).remove("version");
                    items.put(path, copy);
                } else if (items.has(path)) {
                    issued.put(path, items.remove(path));
                } else continue;
                dirty = true;
            }
            if (!dirty) continue;
            store(dir, index, key, items);
            changed = true;
        }
        if (changed) ledger.put("history", index.length() == 0 ? null : index);
        return changed;
    }
}
