package org.srx.export;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

import static org.srx.export.ExportRegistry.*;

final class ExportHistory {
    private static final int BATCH = 256;
    private Map<String, String> misses = new HashMap<>();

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

    private static byte[] verified(File dir, JSONObject entry) throws Exception {
        String hash = entry.getString("hash");
        if (!hash.matches("[0-9a-f]{64}")) throw new IOException("history_key");
        byte[] data = read(new File(dir, hash));
        if (!hash.equals(digest(data))) throw new IOException("history_changed");
        return data;
    }

    private static String part(String path) throws Exception {
        return digest(path.getBytes(StandardCharsets.UTF_8)).substring(0, 1);
    }

    private static void summarize(JSONObject index, String key, JSONObject parts) throws Exception {
        int total = 0, updated = 0;
        for (Iterator<String> it = parts.keys(); it.hasNext();) {
            JSONObject entry = parts.getJSONObject(it.next());
            total += entry.getInt("count");
            updated += entry.getInt("updated");
        }
        if (total == 0) index.remove(key);
        else index.put(key, new JSONObject().put("parts", parts).put("count", total).put("updated", updated));
    }

    // 先写不可变分片，主账本原子切换后，下一轮才回收不再引用的分片。
    private static void store(File dir, JSONObject index, String key, JSONObject items, boolean canSplit) throws Exception {
        if (items.length() == 0) {
            index.remove(key);
            return;
        }
        byte[] data;
        try {
            data = encode(items, true);
        } catch (IOException e) {
            if (!canSplit || !"ledger_limit".equals(e.getMessage())) throw e;
            // 仅在原有桶超限时再分一次，已有账本仍按原路径定位。
            Map<String, JSONObject> groups = new HashMap<>();
            for (Iterator<String> it = items.keys(); it.hasNext();) {
                String path = it.next();
                groups.computeIfAbsent(part(path), k -> new JSONObject()).put(path, items.get(path));
            }
            JSONObject parts = new JSONObject();
            for (Map.Entry<String, JSONObject> group : groups.entrySet()) {
                store(dir, parts, group.getKey(), group.getValue(), false);
            }
            summarize(index, key, parts);
            return;
        }
        String hash = digest(data);
        save(new File(dir, hash), data);
        index.put(key, new JSONObject().put("hash", hash).put("count", items.length())
                .put("updated", updated(items)));
    }

    private static void prune(File dir, JSONObject index) throws Exception {
        if (!dir.exists()) return;
        Set<String> keep = new HashSet<>();
        for (Iterator<String> it = index.keys(); it.hasNext();) {
            JSONObject entry = index.getJSONObject(it.next());
            if (!entry.has("parts")) {
                keep.add(entry.getString("hash"));
                continue;
            }
            JSONObject parts = entry.getJSONObject("parts");
            for (Iterator<String> keys = parts.keys(); keys.hasNext();) {
                keep.add(parts.getJSONObject(keys.next()).getString("hash"));
            }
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

    boolean reconcile(ExportRegistry registry, JSONObject ledger, JSONArray inventory) throws Exception {
        Map<String, String> last = misses;
        misses = new HashMap<>();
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
            JSONObject entry = index.optJSONObject(key);
            if (entry == null || !entry.has("parts")) {
                changed |= merge(dir, index, key, group.getValue(), issued, last, true);
                continue;
            }
            JSONObject parts = entry.getJSONObject("parts");
            Map<String, Set<String>> subsets = new HashMap<>();
            for (String path : group.getValue()) subsets.computeIfAbsent(part(path), k -> new HashSet<>()).add(path);
            for (Map.Entry<String, Set<String>> subset : subsets.entrySet()) {
                changed |= merge(dir, parts, subset.getKey(), subset.getValue(), issued, last, false);
            }
            summarize(index, key, parts);
        }
        if (changed) ledger.put("history", index.length() == 0 ? null : index);
        return changed;
    }

    private boolean merge(File dir, JSONObject index, String key, Set<String> paths, JSONObject issued,
                          Map<String, String> last, boolean canSplit) throws Exception {
        JSONObject entry = index.has(key) ? index.getJSONObject(key) : null;
        String hash = entry == null ? null : entry.getString("hash");
        byte[] data = entry == null ? null : verified(dir, entry);
        JSONObject items = null;
        boolean dirty = false;
        for (String path : paths) {
            // 每轮仍核验分片内容，只复用同一分片上一次已确认不存在的路径。
            if (!issued.has(path) && hash != null && hash.equals(last.get(path))) {
                misses.put(path, hash);
                continue;
            }
            if (items == null) items = data == null ? new JSONObject() : decode(data);
            if (issued.has(path)) {
                Object copy = issued.remove(path);
                if (copy instanceof JSONObject) ((JSONObject) copy).remove("version");
                items.put(path, copy);
            } else if (items.has(path)) {
                issued.put(path, items.remove(path));
            } else {
                if (hash != null) misses.put(path, hash);
                continue;
            }
            dirty = true;
        }
        if (dirty) store(dir, index, key, items, canSplit);
        return dirty;
    }
}
