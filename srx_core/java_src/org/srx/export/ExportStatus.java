package org.srx.export;

import android.util.Log;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Iterator;

import static org.srx.export.ExportRegistry.*;

final class ExportStatus {
    private static File failure(File record) {
        return new File(record.getPath() + ".failure");
    }

    private static File request(File record) {
        return new File(record.getPath() + ".retry");
    }

    static void clear(File record) throws IOException {
        Files.deleteIfExists(request(record).toPath());
        Files.deleteIfExists(failure(record).toPath());
    }

    private static String value(File file) throws IOException {
        try {
            return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        } catch (java.nio.file.NoSuchFileException absent) {
            return "";
        }
    }

    static void report(File record, String id, String reason) {
        File file = failure(record);
        try {
            if (reason.isEmpty()) {
                if (file.exists()) Files.deleteIfExists(file.toPath());
                return;
            }
            String next = id + ":" + reason;
            if (!next.equals(value(file)) && record.exists()) {
                save(file, next.getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            Log.w("SRXExport", "status unavailable", e);
        }
    }

    static boolean requested(File record) {
        return request(record).isFile();
    }

    static boolean consume(File record, String id) throws IOException {
        File file = request(record);
        boolean matches = id.equals(value(file));
        Files.deleteIfExists(file.toPath());
        return matches;
    }

    // 不尝试抢占服务启动锁，进程退出后锁文件仍可能保留旧 PID。
    private static boolean running() throws IOException {
        String pid = value(new File(MODULE, ".export.lock"));
        return pid.matches("[0-9]+") && value(new File("/proc/" + pid + "/cmdline"))
                .contains("\0org.srx.export.ExportService\0");
    }

    static JSONObject query(ExportRegistry registry, String id, boolean retry) throws Exception {
        if (!registry.valid(id)) throw new SecurityException("stale");
        JSONObject ledger = registry.ledger();
        if (!id.equals(ledger.getString("id"))) throw new SecurityException("stale");
        JSONObject issued = ledger.getJSONObject("issued");
        JSONObject queue = ledger.optJSONObject("queue");
        int total = issued.length(), updated = ExportHistory.updated(issued);
        int pending = 0, conflict = 0, skipped = 0, invalid = 0;
        JSONObject history = ledger.optJSONObject("history");
        if (history != null) {
            for (Iterator<String> it = history.keys(); it.hasNext();) {
                JSONObject entry = history.getJSONObject(it.next());
                total += entry.getInt("count");
                updated += entry.getInt("updated");
            }
        }
        if (queue != null) {
            for (Iterator<String> it = queue.keys(); it.hasNext();) {
                JSONObject task = queue.getJSONObject(it.next());
                if (task.optBoolean("conflict")) conflict++;
                else if (task.optBoolean("skipped")) skipped++;
                else if (task.optBoolean("invalid")) invalid++;
                else pending++;
            }
        }
        File record = registry.record;
        boolean running = running();
        String last = value(failure(record));
        String reason = last.startsWith(id + ":") ? last.substring(id.length() + 1) : "";
        File request = request(record);
        boolean requested = id.equals(value(request));
        if (retry && running && !reason.isEmpty() && !requested) {
            save(request, id.getBytes(StandardCharsets.UTF_8));
            requested = true;
        }
        return new JSONObject().put("running", running).put("issued", total)
                .put("updated", updated).put("pending", pending).put("conflict", conflict)
                .put("skipped", skipped).put("invalid", invalid)
                .put("failure", reason).put("requested", requested);
    }
}
