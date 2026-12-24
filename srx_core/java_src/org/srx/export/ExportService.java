package org.srx.export;

import android.content.pm.ApplicationInfo;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.SystemClock;
import android.system.Os;
import android.util.Log;
import org.json.JSONObject;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileLock;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.srx.export.ExportRegistry.*;

public final class ExportService {
    private static final String TAG = "SRXExport";
    private final Map<String, ExportQueue> queues = new HashMap<>();
    private final Map<File, Retry> retries = new HashMap<>();

    static final class Retry {
        private long delay = 5000;
        long until;
        String reason;
        String grant;

        boolean waiting() {
            return SystemClock.elapsedRealtime() < until;
        }

        void fail(Exception e) {
            if (delay == 5000) Log.w(TAG, "delivery paused", e);
            reason = capacityFailure(e) ? "capacity"
                    : e instanceof java.util.concurrent.TimeoutException ? "read"
                    : "notice_timeout".equals(e.getMessage()) || "notice_failed".equals(e.getMessage())
                    ? "notice" : "delivery";
            delay = Math.min(delay * 2, 120000);
            until = SystemClock.elapsedRealtime() + delay;
        }
    }

    private static LocalSocket notifyClient(String client) throws Exception {
        String token = UUID.randomUUID().toString();
        // 直接跟踪实际广播命令，避免超时后遗留 shell 子进程和输出读取线程。
        Process command = new ProcessBuilder("/system/bin/cmd", "activity", "broadcast", "--user", "0",
                "--exclude-stopped-packages", "-n", client + "/com.storage.redirect.x.data.service.ExportNotice",
                "--es", "token", token).redirectErrorStream(true).redirectOutput(new File("/dev/null")).start();
        try {
            command.getOutputStream().close();
            long end = SystemClock.elapsedRealtime() + 30000;
            do {
                if (!command.isAlive() && command.exitValue() != 0) throw new IOException("notice_failed");
                LocalSocket socket = new LocalSocket();
                try {
                    socket.connect(new LocalSocketAddress("srx.export." + token));
                    socket.setSoTimeout(120000);
                    return socket;
                } catch (IOException e) {
                    socket.close();
                    SystemClock.sleep(200);
                }
            } while (SystemClock.elapsedRealtime() < end);
            throw new IOException("notice_timeout");
        } finally {
            if (command.isAlive()) command.destroyForcibly();
        }
    }

    private static int peer(ExportFiles files) throws Exception {
        ExportRegistry registry = files.registry;
        if (!registry.valid(files.id)) throw new SecurityException("revoked");
        ApplicationInfo app = registry.info(registry.client).applicationInfo;
        if ((app.flags & ApplicationInfo.FLAG_STOPPED) != 0) throw new IOException("stopped");
        return app.uid;
    }

    private static void verifyCopy(ExportFiles files, JSONObject file, int uid,
                                   FileDescriptor fd, byte[] copied) throws Exception {
        if (!hex(copied).equals(file.getString("digest"))
                || !MessageDigest.isEqual(copied, ExportFiles.hash(fd, file))) throw new IOException("digest");
        if (files.hasWriter(file)) throw new IOException("writer");
        files.verify(fd, file);
        Os.close(files.open(file));
        if (uid != peer(files)) throw new SecurityException("revoked");
    }

    private static void deliver(ExportFiles files, JSONObject file, JSONObject ledger) throws Exception {
        int uid = peer(files);
        try (LocalSocket socket = notifyClient(files.registry.client)) {
            if (socket.getPeerCredentials().getUid() != uid || uid != peer(files)) throw new SecurityException();
            if (files.hasWriter(file)) return;
            FileDescriptor fd = files.open(file);
            try {
                DataOutputStream out = new DataOutputStream(socket.getOutputStream());
                DataInputStream in = new DataInputStream(socket.getInputStream());
                socket.setFileDescriptorsForSend(new FileDescriptor[]{fd});
                out.writeByte(6);
                socket.setFileDescriptorsForSend(null);
                out.writeUTF(file.getString("task"));
                out.writeUTF(files.id);
                out.writeUTF(files.registry.source);
                out.writeUTF(file.getString("target"));
                out.writeUTF(file.getString("mime"));
                out.writeUTF(file.optString("uri"));
                String path = file.getString("path");
                JSONObject issued = ledger.getJSONObject("issued");
                JSONObject previous = issued.optJSONObject(path);
                out.writeUTF(previous == null ? "" : previous.toString());
                out.writeBoolean(file.getBoolean("skip"));
                int status = in.readUnsignedByte();
                if (status != 1 && status != 4) {
                    file.put(status == 0 ? "invalid" : "conflict", true);
                    if (uid == peer(files)) files.persist(ledger);
                    return;
                }
                byte[] copied = new byte[32];
                in.readFully(copied);
                String uri = in.readUTF();
                if (file.has("uri") && (!uri.equals(file.getString("uri"))
                        || !hex(copied).equals(file.getString("digest")))) {
                    file.put("conflict", true);
                    if (uid == peer(files)) files.persist(ledger);
                    return;
                }
                try {
                    verifyCopy(files, file, uid, fd, copied);
                } catch (Exception e) {
                    out.writeByte(0);
                    throw e;
                }
                boolean skip = file.getBoolean("skip") && status == 1;
                if (skip && ExportFiles.occupied(file.getString("target"))) {
                    file.put("skipped", true);
                    files.persist(ledger);
                    out.writeByte(0);
                    return;
                }
                // 先绑定唯一 URI，回执丢失时只允许复核同一份副本。
                file.put("uri", uri);
                files.persist(ledger);
                if (uid != peer(files)) throw new SecurityException("revoked");
                Os.close(files.open(file));
                out.writeByte(1);
                int receipt = in.readUnsignedByte();
                if (uid != peer(files)) throw new SecurityException("revoked");
                if (receipt != 1) {
                    file.put(receipt == 3 ? "skipped" : "conflict", true);
                    files.persist(ledger);
                    return;
                }
                String name = in.readUTF();
                if (uid != peer(files)) throw new SecurityException("revoked");
                ledger.getJSONObject("queue").remove(path);
                issued.put(path, new JSONObject().put("uri", uri).put("name", name)
                        .put("version", file.getString("version")).put("digest", file.getString("digest"))
                        .put("rule", file.getString("rule")));
                files.persist(ledger);
            } finally {
                Os.close(fd);
            }
        }
    }

    // 仅发送本地事务编号，由应用在授权锁内核对并清理自己的待发布行。
    private static void reconcile(ExportFiles files, JSONObject ledger, int uid) throws Exception {
        ExportRegistry registry = files.registry;
        File directory = new File(registry.local.getParentFile().getParentFile(), "export_pending");
        File[] records = directory.listFiles();
        if (records == null || records.length == 0) return;
        Set<String> live = new HashSet<>();
        JSONObject queue = ledger.getJSONObject("queue");
        for (java.util.Iterator<String> it = queue.keys(); it.hasNext();) {
            JSONObject task = queue.getJSONObject(it.next());
            if (!task.optBoolean("conflict") && !task.optBoolean("invalid") && !task.optBoolean("skipped")) live.add(task.getString("task"));
        }
        for (File record : records) {
            String name = record.getName();
            if (!name.endsWith(".json")) continue;
            String task = name.substring(0, name.length() - 5);
            if (live.contains(task) || !files.id.equals(json(read(record)).getString("grant"))) continue;
            try (LocalSocket socket = notifyClient(registry.client)) {
                if (socket.getPeerCredentials().getUid() != uid || uid != peer(files)) throw new SecurityException();
                DataOutputStream out = new DataOutputStream(socket.getOutputStream());
                out.writeByte(5);
                out.writeUTF(task);
                out.writeUTF(files.id);
                out.writeUTF(registry.source);
                if (socket.getInputStream().read() != 1) throw new IOException("cleanup");
            }
            return;
        }
    }

    private void check(ExportRegistry registry, String id) throws Exception {
        if (!registry.valid(id)) {
            queues.remove(id);
            return;
        }
        ApplicationInfo client = registry.info(registry.client).applicationInfo;
        if ((client.flags & ApplicationInfo.FLAG_STOPPED) != 0) return;
        ExportFiles files = new ExportFiles(registry, id);
        JSONObject ledger = registry.ledger();
        if (!id.equals(ledger.getString("id"))) return;
        if (!registry.boot.equals(ledger.getString("boot"))) {
            ledger.put("boot", registry.boot).put("ctime", registry.changeTime());
            if (!registry.valid(id)) return;
            files.persist(ledger);
        }
        ExportQueue queue = queues.get(id);
        if (queue == null) {
            queue = new ExportQueue(registry.boot);
            queues.put(id, queue);
        }
        JSONObject ready = queue.next(files, ledger);
        if (ready == null) {
            reconcile(files, ledger, client.uid);
            return;
        }
        String task = ready.getString("task");
        try {
            deliver(files, ready, ledger);
            queue.completed(task);
        } catch (Exception e) {
            queue.defer(task, e);
        }
    }

    private void run() {
        while (MODULE.isDirectory() && !new File(MODULE, "disable").exists() && !new File(MODULE, "remove").exists()) {
            Set<File> recordsSeen = new HashSet<>();
            Set<String> active = new HashSet<>();
            for (String client : new String[]{"com.storage.redirect.x", "com.storage.redirect.x.debug"}) {
                File[] records = new File(STATE, client).listFiles();
                if (records == null) continue;
                for (File file : records) {
                    String name = file.getName();
                    if (!name.endsWith(".json")) continue;
                    recordsSeen.add(file);
                    Retry retry = retries.get(file);
                    if (retry != null && retry.grant == null && retry.waiting()) continue;
                    String id = null;
                    try {
                        id = json(read(file)).getString("id");
                        active.add(id);
                        // 同一路径重新授权后不能继承上一代扫描退避。
                        if (retry != null && !id.equals(retry.grant)) {
                            retries.remove(file);
                            retry = null;
                        }
                        if (ExportStatus.requested(file) && ExportStatus.consume(file, id)) {
                            ExportQueue queue = queues.get(id);
                            if (queue != null) queue.retryNow();
                        } else if (retry != null && retry.waiting()) continue;
                        check(new ExportRegistry(client, name.substring(0, name.length() - 5)), id);
                        ExportQueue queue = queues.get(id);
                        ExportStatus.report(file, id, queue == null ? "" : queue.failure());
                        retries.remove(file);
                    } catch (Exception e) {
                        Retry failed = retries.computeIfAbsent(file, key -> new Retry());
                        failed.grant = id;
                        failed.fail(e);
                        if (id != null) ExportStatus.report(file, id,
                                "delivery".equals(failed.reason) ? "scan" : failed.reason);
                    }
                }
            }
            queues.keySet().retainAll(active);
            retries.keySet().retainAll(recordsSeen);
            SystemClock.sleep(5000);
        }
    }

    public static void main(String[] args) throws Exception {
        if (Os.getuid() != 0) throw new SecurityException();
        Os.umask(0077);
        try (RandomAccessFile lock = new RandomAccessFile(new File(MODULE, ".export.lock"), "rw");
             FileLock lease = lock.getChannel().tryLock()) {
            if (lease == null) return;
            lock.setLength(0);
            lock.writeBytes(Integer.toString(Os.getpid()));
            new ExportService().run();
        }
    }
}
