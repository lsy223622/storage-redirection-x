package org.srx.export;

import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.system.Os;
import android.system.StructStat;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static android.system.OsConstants.*;
import static org.srx.export.ExportRegistry.*;

final class ExportFiles {
    private static final int MAX_RESPONSE = 8 * 1024 * 1024;
    private static final Timer TIMEOUTS = new Timer("srx-export-timeout", true);
    // 串行交付只需一个读取线程，另一个保留给上次超时的系统调用尚未返回的情况。
    private static final ThreadPoolExecutor READERS = new ThreadPoolExecutor(
            0, 2, 30, TimeUnit.SECONDS, new SynchronousQueue<>(), task -> {
                // 注册命令返回后，空闲读取线程不应阻止进程退出。
                Thread thread = new Thread(task, "srx-export-reader");
                thread.setDaemon(true);
                return thread;
            });
    private static final Set<String> READING = ConcurrentHashMap.newKeySet();
    final ExportRegistry registry;
    final String id;
    private final int uid;
    private int provider;
    private final JSONObject publications = new JSONObject();

    ExportFiles(ExportRegistry registry, String id) throws Exception {
        this.registry = registry;
        this.id = java.util.UUID.fromString(id).toString();
        uid = registry.info(registry.source).applicationInfo.uid;
    }

    void publications() throws Exception {
        android.os.Bundle result = ExportProof.fetch(registry, id, uid);
        if (result == null) return;
        android.os.Bundle versions = result.getBundle("versions");
        int owner = result.getInt("provider");
        if (versions == null || owner < 10000 || owner >= 20000 || owner == uid) return;
        provider = owner;
        for (String path : versions.keySet()) publications.put(path, versions.getString(path));
    }

    JSONArray scan(JSONObject ledger) throws Exception {
        JSONObject doc = json(read(registry.draft));
        JSONObject config = json(read(registry.config)).getJSONObject("users").getJSONObject("0");
        JSONObject paths = config.optJSONObject("path_mappings");
        JSONArray pairs = new JSONArray();
        if (paths != null) {
            Iterator<String> keys = paths.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                pairs.put(new JSONArray().put(key).put(paths.getString(key)));
            }
        }
        JSONObject isolation = new JSONObject().put("package_name", registry.source)
                .put("enabled", config.getBoolean("enabled")).put("path_mappings", pairs)
                .put("allowed_real_paths", config.opt("allowed_real_paths") == null
                        ? new JSONArray() : config.getJSONArray("allowed_real_paths"));
        JSONObject request = new JSONObject().put("document", doc).put("uid", uid)
                .put("isolation", isolation);
        if (ledger != null) {
            JSONObject baseline = ledger.getJSONObject("baseline");
            JSONObject tracked = new JSONObject();
            for (Iterator<String> it = baseline.keys(); it.hasNext();) {
                String inode = it.next();
                JSONObject entry = baseline.optJSONObject(inode);
                if (entry != null && !entry.isNull("generation")) tracked.put(inode, ledger.getLong("enabled"));
            }
            request.put("tracked", tracked);
            publications();
            request.put("provider", provider).put("publications", publications);
        }
        return execute("versioned_inventory", request).getJSONArray("files");
    }

    Set<Long> writers(List<JSONObject> files) throws Exception {
        Set<Long> busy = new HashSet<>();
        if (files.isEmpty()) return busy;
        JSONArray identities = new JSONArray();
        for (JSONObject file : files) {
            String version = file.getString("version");
            long device = Long.parseLong(version.substring(0, version.indexOf(':')));
            identities.put(new JSONArray().put(device).put(file.getLong("inode")).put(file.getString("path")));
        }
        JSONObject request = new JSONObject().put("uid", uid).put("files", identities);
        if (files.stream().anyMatch(file -> file.has("provider"))) request.put("provider", provider);
        JSONArray result = execute("writers", request).getJSONArray("busy");
        for (int i = 0; i < result.length(); i++) busy.add(result.getLong(i));
        return busy;
    }

    boolean hasWriter(JSONObject file) throws Exception {
        return !writers(java.util.Collections.singletonList(file)).isEmpty();
    }

    private JSONObject execute(String operation, JSONObject request) throws Exception {
        byte[] input = new JSONObject().put(operation, request).toString().getBytes(StandardCharsets.UTF_8);
        File tool = new File(MODULE, "bin/" + Build.SUPPORTED_ABIS[0] + "/srx_export");
        Process process = new ProcessBuilder(tool.getPath()).redirectErrorStream(true).start();
        // 管道读写也可能阻塞，仅限制 waitFor 无法解除这些等待。
        TimerTask timeout = new TimerTask() {
            @Override public void run() {
                process.destroyForcibly();
            }
        };
        TIMEOUTS.schedule(timeout, 30000);
        try {
            try (OutputStream out = process.getOutputStream()) {
                out.write(input);
            }
            ByteArrayOutputStream result = new ByteArrayOutputStream();
            try (InputStream stream = process.getInputStream()) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = stream.read(buf)) != -1) {
                    if (result.size() + n > MAX_RESPONSE) throw new IOException("response_limit");
                    result.write(buf, 0, n);
                }
            }
            if (process.waitFor() != 0) {
                String error = json(result.toByteArray()).optString("error");
                if (error.equals("inventory_limit") || error.equals("request_too_large")) {
                    throw new IOException("inventory_limit");
                }
                throw new IOException(operation);
            }
            return json(result.toByteArray());
        } finally {
            timeout.cancel();
            TIMEOUTS.purge();
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    JSONObject baseline(boolean includeChanges) throws Exception {
        // 只让确认线程落盘，超时后即使阻塞读取返回也不能创建基线。
        FutureTask<JSONObject> task = new FutureTask<>(() -> buildBaseline(includeChanges));
        Thread worker = new Thread(task, "srx-export-baseline");
        worker.setDaemon(true);
        worker.start();
        try {
            return task.get(30, TimeUnit.SECONDS);
        } finally {
            task.cancel(true);
        }
    }

    static String scope(JSONObject file) throws Exception {
        String pair = new JSONArray().put(file.getString("path")).put(file.getString("rule")).toString();
        return ExportRegistry.digest(pair.getBytes(StandardCharsets.UTF_8));
    }

    private JSONObject buildBaseline(boolean includeChanges) throws Exception {
        String ctime = registry.changeTime();
        long enabled = System.currentTimeMillis();
        JSONArray files = scan(null);
        JSONObject previous = new JSONObject();
        List<JSONObject> history = new java.util.ArrayList<>();
        for (int i = 0; i < files.length(); i++) {
            JSONObject file = files.getJSONObject(i);
            JSONObject entry = new JSONObject().put("generation", file.opt("generation"));
            previous.put(file.getString("inode"), entry);
            if (includeChanges && file.optBoolean("newVersion")) history.add(file);
        }
        Set<Long> busy = writers(history);
        for (JSONObject file : history) {
            if (Thread.interrupted()) throw new InterruptedException();
            if (busy.contains(file.getLong("inode"))) continue;
            String hash = ExportQueue.digest(this, file);
            if (hash == null) continue;
            previous.getJSONObject(file.getString("inode")).put("digest", hash)
                    .put("scope", scope(file));
        }
        for (Long inode : writers(history)) previous.getJSONObject(inode.toString()).remove("digest");
        return new JSONObject().put("id", id).put("baseline", previous)
                .put("boot", registry.boot).put("ctime", ctime)
                .put("enabled", enabled).put("issued", new JSONObject());
    }

    void persist(JSONObject ledger) throws Exception {
        withStateLock(() -> {
            registry.requireGrant(id);
            registry.saveLedger(ledger);
            return null;
        });
    }

    boolean reconcileHistory(ExportHistory history, JSONObject ledger, JSONArray inventory) throws Exception {
        return withStateLock(() -> {
            registry.requireGrant(id);
            return history.reconcile(registry, ledger, inventory);
        });
    }

    // 仅检查物理目录中是否有同名项，不打开或改写已有目标。
    static boolean occupied(String target) throws Exception {
        int split = target.lastIndexOf('/');
        String name = target.substring(split + 1);
        FileDescriptor dir = openRelative("data/media/0/" + target.substring(0, split));
        try {
            Method number = FileDescriptor.class.getDeclaredMethod("getInt$");
            number.setAccessible(true);
            java.nio.file.Path folder = new File("/proc/self/fd/" + number.invoke(dir)).toPath();
            try (java.nio.file.DirectoryStream<java.nio.file.Path> entries = java.nio.file.Files.newDirectoryStream(folder)) {
                for (java.nio.file.Path entry : entries) {
                    if (name.equalsIgnoreCase(entry.getFileName().toString())) return true;
                }
            }
            return false;
        } finally {
            Os.close(dir);
        }
    }

    // 每一级都在已打开的父目录上解析，不跟随来源控制的链接。
    FileDescriptor open(JSONObject file) throws Exception {
        String path = "data/media/0/Android/data/" + registry.source + "/sdcard/" + file.getString("path");
        FileDescriptor fd = openRelative(path);
        try {
            verify(fd, file);
            return fd;
        } catch (Exception e) {
            Os.close(fd);
            throw e;
        }
    }

    private static FileDescriptor openRelative(String path) throws Exception {
        Method number = FileDescriptor.class.getDeclaredMethod("getInt$");
        number.setAccessible(true);
        FileDescriptor fd = Os.open("/", O_RDONLY | O_CLOEXEC, 0);
        try {
            for (String part : path.split("/")) {
                if (part.equals("..") || part.equals(".") || part.isEmpty()) throw new SecurityException();
                FileDescriptor next = Os.open("/proc/self/fd/" + number.invoke(fd) + "/" + part,
                        O_RDONLY | O_NOFOLLOW | O_CLOEXEC | O_NONBLOCK, 0);
                Os.close(fd);
                fd = next;
            }
            return fd;
        } catch (Exception e) {
            Os.close(fd);
            throw e;
        }
    }

    void verify(FileDescriptor fd, JSONObject file) throws Exception {
        StructStat s = Os.fstat(fd);
        String version = s.st_dev + ":" + s.st_ino + ":" + s.st_size + ":" + s.st_mtim.tv_sec
                + ":" + s.st_mtim.tv_nsec + ":" + s.st_ctim.tv_sec + ":" + s.st_ctim.tv_nsec;
        boolean published = provider > 0 && s.st_uid == provider && file.optInt("provider") == provider
                && version.equals(publications.optString(file.getString("path")));
        if (!S_ISREG(s.st_mode) || s.st_nlink != 1 || (s.st_uid != uid && !published) || s.st_size <= 0
                || !version.equals(file.getString("version"))) throw new IOException("changed");
    }

    static byte[] hash(FileDescriptor fd, JSONObject file) throws Exception {
        String version = file.getString("version");
        String mime = file.getString("mime");
        if (!READING.add(version)) throw new TimeoutException("read_pending");
        ParcelFileDescriptor copy;
        try {
            copy = ParcelFileDescriptor.dup(fd);
        } catch (IOException e) {
            READING.remove(version);
            throw e;
        }
        FutureTask<byte[]> task = new FutureTask<>(() -> digest(copy.getFileDescriptor(), mime));
        try {
            READERS.execute(() -> {
                // 取消不能保证中断内核读取，FD 必须由实际读取线程在返回后释放。
                try (ParcelFileDescriptor owned = copy) {
                    task.run();
                } catch (IOException e) {
                    android.util.Log.w("SRXExport", "close reader", e);
                } finally {
                    READING.remove(version);
                }
            });
        } catch (RejectedExecutionException e) {
            READING.remove(version);
            copy.close();
            throw new TimeoutException("read_capacity");
        }
        try {
            return task.get(120, TimeUnit.SECONDS);
        } finally {
            task.cancel(true);
        }
    }

    private static byte[] digest(FileDescriptor fd, String mime) throws Exception {
        if (!ExportMedia.matches(fd, mime)) return null;
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[262144];
        long length = Os.fstat(fd).st_size;
        for (long offset = 0; offset < length;) {
            if (Thread.interrupted()) throw new InterruptedException();
            int n = Os.pread(fd, buf, 0, (int) Math.min(length - offset, buf.length), offset);
            if (n <= 0) throw new IOException("short_read");
            sha.update(buf, 0, n);
            offset += n;
        }
        return sha.digest();
    }
}
