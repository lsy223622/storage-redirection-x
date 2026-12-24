package org.srx.export;

import android.system.Os;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.FileDescriptor;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeoutException;

final class ExportQueue {
    private static final int MAX_READY = 32;
    private final ExportHistory history = new ExportHistory();
    private final Map<String, String> observations = new HashMap<>();
    private final Map<String, ExportService.Retry> retries = new HashMap<>();
    private final String boot;
    private boolean lastWasRetry;

    void completed(String task) {
        retries.remove(task);
    }

    void retryNow() {
        for (ExportService.Retry retry : retries.values()) retry.until = 0;
    }

    String failure() {
        return retries.isEmpty() ? "" : retries.values().iterator().next().reason;
    }

    void defer(String task, Exception error) {
        retries.computeIfAbsent(task, key -> new ExportService.Retry()).fail(error);
    }

    ExportQueue(String boot) {
        this.boot = boot;
    }

    static String digest(ExportFiles files, JSONObject file) throws Exception {
        FileDescriptor fd = files.open(file);
        try {
            byte[] hash = ExportFiles.hash(fd, file);
            if (hash == null) return null;
            files.verify(fd, file);
            return ExportRegistry.hex(hash);
        } finally {
            Os.close(fd);
        }
    }

    private JSONObject enqueue(ExportFiles files, JSONObject file) throws Exception {
        String hash = digest(files, file);
        if (hash == null) return file.put("invalid", true).put("boot", boot);
        return file.put("task", UUID.randomUUID().toString()).put("boot", boot)
                .put("digest", hash);
    }

    private boolean resume(ExportFiles files, JSONObject task, JSONObject file) throws Exception {
        // 跨开机 ctime 可以变化，仍须匹配文件身份、大小、mtime 和内容。
        String[] old = task.getString("version").split(":");
        String[] now = file.getString("version").split(":");
        for (int i = 0; i < 5; i++) {
            if (!old[i].equals(now[i])) return false;
        }
        return task.getString("digest").equals(digest(files, file));
    }

    // 旧基线没有代次和明确同意，无法证明是新文件时继续隔离。
    private static boolean eligible(JSONObject baseline, JSONObject file) throws Exception {
        String inode = file.getString("inode");
        if (!baseline.has(inode)) return true;
        JSONObject entry = baseline.optJSONObject(inode);
        if (entry == null) return false;
        if (!entry.isNull("generation") && !file.isNull("generation")
                && entry.getLong("generation") != file.getLong("generation")) return true;
        if (!entry.has("digest") || !file.getBoolean("newVersion")) return false;
        if (entry.has("scope")) {
            if (!ExportFiles.scope(file).equals(entry.getString("scope"))) return false;
        } else if (!file.getString("path").equals(entry.getString("path"))
                || !file.getString("rule").equals(entry.getString("rule"))) return false;
        if (file.getString("version").equals(entry.optString("unchanged"))) return false;
        file.put("initialDigest", entry.getString("digest"));
        return true;
    }

    JSONObject next(ExportFiles files, JSONObject ledger) throws Exception {
        JSONArray inventory = files.scan(ledger);
        JSONObject queue = ledger.optJSONObject("queue");
        if (queue == null) {
            queue = new JSONObject();
            ledger.put("queue", queue);
        }
        JSONObject issued = ledger.getJSONObject("issued");
        Set<String> present = new HashSet<>();
        boolean changed = files.reconcileHistory(history, ledger, inventory);
        JSONObject ready = null;
        JSONObject retry = null;
        long earliest = Long.MAX_VALUE;
        ArrayList<JSONObject> stable = new ArrayList<>();
        for (int i = 0; i < inventory.length(); i++) {
            JSONObject file = inventory.getJSONObject(i);
            String path = file.getString("path");
            if (file.getLong("modified") <= ledger.getLong("enabled")
                    || !eligible(ledger.getJSONObject("baseline"), file)) continue;
            JSONObject previous = issued.optJSONObject(path);
            // 旧账本只有 URI，缺乏可复核的副本身份，继续保留首份。
            if (issued.has(path) && previous == null) continue;
            present.add(path);
            String version = file.getString("version");
            if (previous != null && version.equals(previous.optString("version"))) continue;
            // 已暂停的冲突及相同版本的无效文件不需要重复枚举来源进程的写句柄。
            JSONObject task = queue.optJSONObject(path);
            if (task != null && (task.optBoolean("conflict") || task.optBoolean("skipped") ||
                    (task.optBoolean("invalid") && version.equals(task.getString("version"))))) continue;
            if (version.equals(observations.put(path, version))) stable.add(file);
        }
        Set<Long> busy = files.writers(stable);
        // 只计算能交付的同版本任务，写入中、暂停或退避的项不能挡住其他来源文件。
        int available = MAX_READY;
        for (JSONObject file : stable) {
            JSONObject task = queue.optJSONObject(file.getString("path"));
            if (task != null && !busy.contains(file.getLong("inode"))
                    && file.getString("version").equals(task.getString("version"))
                    && !retries.containsKey(task.optString("task"))) available--;
        }
        int admitted = 0;
        for (JSONObject file : stable) {
            String path = file.getString("path");
            String version = file.getString("version");
            JSONObject task = queue.optJSONObject(path);
            if (task != null && task.optBoolean("invalid")) task = null;
            if (busy.contains(file.getLong("inode"))) {
                observations.remove(path);
                continue;
            }
            ExportService.Retry read = retries.get(version);
            if (read != null && read.waiting()) continue;
            try {
                if (task != null && !boot.equals(task.getString("boot"))) {
                    if (!resume(files, task, file)) {
                        task.put("conflict", true);
                        changed = true;
                        continue;
                    }
                    task.put("version", version).put("boot", boot);
                    changed = true;
                }
                if (task == null || !version.equals(task.getString("version"))) {
                    if (task != null && task.has("uri")) {
                        task.put("conflict", true);
                        changed = true;
                        continue;
                    }
                    if (admitted >= 8 || available <= 0) continue;
                    admitted++;
                    String initial = file.optString("initialDigest");
                    file.remove("initialDigest");
                    task = enqueue(files, file);
                    if (!initial.isEmpty() && initial.equals(task.optString("digest"))) {
                        queue.remove(path);
                        ledger.getJSONObject("baseline").getJSONObject(file.getString("inode"))
                                .put("unchanged", version);
                        changed = true;
                        continue;
                    }
                    JSONObject previous = issued.optJSONObject(path);
                    if (previous != null && !task.optBoolean("invalid")) {
                        boolean same = previous.getString("digest").equals(task.getString("digest"));
                        if (!previous.getString("rule").equals(file.getString("rule"))) {
                            task.put("conflict", true);
                        } else if (same || !file.getBoolean("newVersion")) {
                            previous.put("version", version).put("updated", !same);
                            queue.remove(path);
                            changed = true;
                            continue;
                        }
                    }
                    queue.put(path, task);
                    if (!task.optBoolean("invalid") && !task.optBoolean("conflict")) available--;
                    changed = true;
                }
                retries.remove(version);
            } catch (TimeoutException e) {
                defer(version, e);
                continue;
            }
            if (!task.optBoolean("invalid") && !task.optBoolean("conflict")
                    && task.getString("target").equals(file.getString("target"))) {
                task.put("mime", file.getString("mime")).put("rule", file.getString("rule"))
                        .put("skip", file.getBoolean("skip") && !issued.has(path));
                ExportService.Retry failure = retries.get(task.getString("task"));
                if (failure == null) {
                    if (ready == null) ready = task;
                } else if (!failure.waiting() && failure.until < earliest) {
                    earliest = failure.until;
                    retry = task;
                }
            }
        }
        observations.keySet().retainAll(present);
        Iterator<String> keys = queue.keys();
        while (keys.hasNext()) {
            String path = keys.next();
            if (present.contains(path)) continue;
            JSONObject task = queue.getJSONObject(path);
            if (task.has("uri")) {
                // 已发过许可的路径不能在来源消失后重新交付。
                if (task.optBoolean("conflict")) continue;
                task.put("conflict", true);
            } else {
                keys.remove();
            }
            changed = true;
        }
        if (changed) {
            if (!files.registry.valid(files.id)) throw new SecurityException("revoked");
            files.persist(ledger);
        }
        if (!retries.isEmpty()) {
            Set<String> active = new HashSet<>();
            for (Iterator<String> it = queue.keys(); it.hasNext();) {
                active.add(queue.getJSONObject(it.next()).optString("task"));
            }
            active.addAll(observations.values());
            retries.keySet().retainAll(active);
        }
        // 连续新增文件时仍给到期任务机会，连续失败也不能独占队列。
        lastWasRetry = retry != null && (ready == null || !lastWasRetry);
        return lastWasRetry ? retry : ready;
    }
}
