package org.srx.export;

import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

public final class ExportRegistry {
    private static final int MAX_FILE = 1024 * 1024;
    private static final int MAX_LEDGER = 8 * MAX_FILE;
    static final File MODULE = new File("/data/adb/modules/storage.redirect.x");
    static final File STATE = new File(MODULE, "exports");
    final String client;
    final String source;
    final File draft;
    final File config;
    final File local;
    final File record;
    final File state;
    final String boot;
    private final Object manager;
    private final Class<?> api;

    ExportRegistry(String client, String source) throws Exception {
        if (Os.getuid() != 0 || !client.matches("com[.]storage[.]redirect[.]x([.]debug)?")
                || !source.matches("[A-Za-z0-9_]+([.][A-Za-z0-9_]+)+") || source.equals(client)) {
            throw new SecurityException();
        }
        this.client = client;
        this.source = source;
        File home = new File("/data/user/0/" + client + "/no_backup");
        draft = new File(home, "export_rules/" + source + ".json");
        local = new File(home, "export_grants/" + source + ".json");
        config = new File(MODULE, "config/apps/" + source + ".json");
        record = new File(new File(STATE, client), source + ".json");
        state = new File(record.getParent(), source + ".state");
        boot = Files.readAllLines(new File("/proc/sys/kernel/random/boot_id").toPath()).get(0);
        api = Class.forName("android.content.pm.IPackageManager");
        manager = Class.forName("android.app.ActivityThread").getMethod("getPackageManager").invoke(null);
    }

    static String digest(byte[] data) throws Exception {
        return hex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    static String hex(byte[] hash) {
        StringBuilder hex = new StringBuilder();
        for (byte b : hash) {
            hex.append(Character.forDigit((b & 255) >> 4, 16)).append(Character.forDigit(b & 15, 16));
        }
        return hex.toString();
    }

    static byte[] read(File file) throws Exception {
        StructStat st = Os.lstat(file.getPath());
        if (!OsConstants.S_ISREG(st.st_mode) || st.st_size > MAX_FILE || st.st_nlink != 1) {
            throw new IOException("invalid_file");
        }
        return Files.readAllBytes(file.toPath());
    }

    static JSONObject json(byte[] data) throws Exception {
        return new JSONObject(new String(data, StandardCharsets.UTF_8));
    }

    JSONObject ledger() throws Exception {
        JSONObject ledger = decode(read(state));
        if (ledger.has("history")) ledger.put("issued", ledger.remove("activeIssued"));
        return ledger;
    }

    static JSONObject decode(byte[] data) throws Exception {
        if (data.length < 2 || data[0] != 0x1f || data[1] != (byte) 0x8b) return json(data);
        try (GZIPInputStream input = new GZIPInputStream(new ByteArrayInputStream(data))) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[16384];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (output.size() + count > MAX_LEDGER) throw new IOException("ledger_limit");
                output.write(buffer, 0, count);
            }
            return json(output.toByteArray());
        }
    }

    void saveLedger(JSONObject ledger) throws Exception {
        // 旧执行端只认识完整的 issued，不能把归档后的活跃子集当作全部交付记录。
        if (ledger.has("history")) ledger.put("activeIssued", ledger.remove("issued"));
        try {
            save(state, encode(ledger, false));
        } finally {
            if (ledger.has("history")) ledger.put("issued", ledger.remove("activeIssued"));
        }
    }

    static byte[] encode(JSONObject ledger, boolean archive) throws Exception {
        byte[] data = ledger.toString().getBytes(StandardCharsets.UTF_8);
        if (data.length > MAX_LEDGER) throw new IOException("ledger_limit");
        if (archive || data.length > MAX_FILE) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            try (GZIPOutputStream gzip = new GZIPOutputStream(output)) {
                gzip.write(data);
            }
            if (output.size() > MAX_FILE) throw new IOException("ledger_limit");
            data = output.toByteArray();
        }
        return data;
    }

    @SuppressWarnings("deprecation")
    PackageInfo info(String name) throws Exception {
        boolean modern = android.os.Build.VERSION.SDK_INT >= 33;
        Class<?> flags = modern ? long.class : int.class;
        Object mask = Integer.valueOf(PackageManager.GET_SIGNING_CERTIFICATES);
        if (modern) mask = Long.valueOf(PackageManager.GET_SIGNING_CERTIFICATES);
        PackageInfo p = (PackageInfo) api.getMethod("getPackageInfo", String.class, flags, int.class)
                .invoke(manager, name, mask, 0);
        if (p == null || !name.equals(p.packageName) || p.sharedUserId != null || p.firstInstallTime <= 0
                || !p.applicationInfo.enabled || p.signingInfo.getApkContentsSigners().length != 1) {
            throw new SecurityException("package");
        }
        int uid = p.applicationInfo.uid;
        String[] names = (String[]) api.getMethod("getPackagesForUid", int.class).invoke(manager, uid);
        if (uid < 10000 || uid > 19999 || names == null || names.length != 1 || !name.equals(names[0])) {
            throw new SecurityException("uid");
        }
        return p;
    }

    private String identity(String name) throws Exception {
        PackageInfo p = info(name);
        StructStat data = Os.lstat("/data/user/0/" + name);
        if (!OsConstants.S_ISDIR(data.st_mode) || data.st_uid != p.applicationInfo.uid) {
            throw new SecurityException("data");
        }
        Signature signer = p.signingInfo.getApkContentsSigners()[0];
        Object installer = api.getMethod("getInstallerPackageName", String.class).invoke(manager, name);
        return name + "/" + p.applicationInfo.uid + "/" + p.firstInstallTime + "/" + data.st_ino
                + "/" + digest(signer.toByteArray()) + "/" + installer;
    }

    String snapshot() throws Exception {
        if (new File(MODULE, "disable").exists() || new File(MODULE, "remove").exists()) {
            throw new SecurityException("disabled");
        }
        byte[] rules = read(draft);
        JSONObject doc = json(rules);
        byte[] routes = read(config);
        if (!source.equals(doc.getString("package_name"))
                || !"external_primary".equals(doc.getJSONObject("users").getJSONObject("0").getString("volume"))
                || !json(routes).getJSONObject("users").getJSONObject("0").getBoolean("enabled")) {
            throw new SecurityException("isolation");
        }
        StructStat st = Os.stat(config.getPath());
        String binding = "0/external_primary/" + Os.stat("/data/media/0").st_ino
                + "/" + identity(client) + "/" + identity(source) + "/" + digest(rules)
                + "/" + digest(routes) + "/" + st.st_ino + "/" + st.st_mtim.tv_sec + "/" + st.st_mtim.tv_nsec;
        return digest(binding.getBytes(StandardCharsets.UTF_8));
    }

    // 开机期间系统会重设 ctime。跨开机先核对内容、inode 与 mtime，再建立当次启动的约束。
    String changeTime() throws Exception {
        StructStat st = Os.stat(config.getPath());
        return st.st_ctim.tv_sec + "/" + st.st_ctim.tv_nsec;
    }

    static void save(File file, byte[] bytes) throws Exception {
        File directory = file.getParentFile();
        Files.createDirectories(directory.toPath());
        Os.chmod(directory.getPath(), 0700);
        File temp = File.createTempFile("txn", null, directory);
        try {
            try (FileOutputStream stream = new FileOutputStream(temp)) {
                stream.write(bytes);
                stream.getFD().sync();
            }
            Os.rename(temp.getPath(), file.getPath());
        } finally {
            Files.deleteIfExists(temp.toPath());
        }
        FileDescriptor fd = Os.open(directory.getPath(), OsConstants.O_RDONLY, 0);
        try {
            Os.fsync(fd);
        } finally {
            Os.close(fd);
        }
    }

    // 服务和注册命令分属不同进程。锁文件不能随账本替换或撤销而删除。
    static <T> T withStateLock(Callable<T> action) throws Exception {
        try (FileChannel channel = FileChannel.open(new File(MODULE, ".export-state.lock").toPath(),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock lock = channel.lock()) {
            return action.call();
        }
    }

    // 注册只接受 Root 主动提交的本机确认，任务连接不能创建或刷新授权。
    void register(String id) throws Exception {
        byte[] grant = read(local);
        JSONObject data = json(grant);
        if (!UUID.fromString(id).toString().equals(data.getString("id"))
                || !snapshot().equals(data.getString("snapshot"))) throw new SecurityException("stale");
        if (data.getInt("delivery") != 1) throw new SecurityException("confirmation");
        ExportFiles files = new ExportFiles(this, id);
        JSONObject baseline = files.baseline(data.optBoolean("includeChanges"));
        files.publications();
        if (!snapshot().equals(data.getString("snapshot"))) throw new SecurityException("changed");
        withStateLock(() -> {
            if (!MessageDigest.isEqual(grant, read(local))) throw new SecurityException("changed");
            saveLedger(baseline);
            ExportStatus.clear(record);
            save(record, grant);
            return null;
        });
    }

    void requireGrant(String id) throws Exception {
        if (!record.isFile() || !local.isFile()) throw new SecurityException("revoked");
        byte[] grant = read(record);
        if (!id.equals(json(grant).getString("id")) || !MessageDigest.isEqual(grant, read(local))) {
            throw new SecurityException("revoked");
        }
    }

    private void revoke() throws Exception {
        withStateLock(() -> {
            Files.deleteIfExists(record.toPath());
            Files.deleteIfExists(state.toPath());
            ExportHistory.clear(this);
            ExportStatus.clear(record);
            return null;
        });
        ExportProof.fetch(this, null, 0);
    }

    boolean valid(String id) throws Exception {
        if (!record.isFile() || !local.isFile()) return false;
        byte[] grant = read(record);
        JSONObject data = json(grant);
        if (data.optInt("delivery") != 1 || !id.equals(data.getString("id"))
                || !MessageDigest.isEqual(grant, read(local)) || !snapshot().equals(data.getString("snapshot"))) {
            return false;
        }
        JSONObject ledger = ledger();
        if (!ledger.has("boot") || !ledger.has("ctime")) return false;
        return id.equals(ledger.getString("id")) && (!boot.equals(ledger.getString("boot"))
                || changeTime().equals(ledger.getString("ctime")));
    }

    static boolean capacityFailure(Throwable error) {
        if (error instanceof java.util.concurrent.ExecutionException) error = error.getCause();
        if (!(error instanceof IOException)) return false;
        String message = error.getMessage();
        return "ledger_limit".equals(message) || "inventory_limit".equals(message) || "response_limit".equals(message);
    }

    public static void main(String[] args) throws Exception {
        Os.umask(0077);
        ExportRegistry registry = new ExportRegistry(args[1], args[2]);
        switch (args[0]) {
            case "snapshot":
                System.out.println(registry.snapshot());
                return;
            case "register":
                try {
                    registry.register(args[3]);
                } catch (java.util.concurrent.TimeoutException timeout) {
                    System.out.println("baseline_timeout");
                    return;
                } catch (IOException | java.util.concurrent.ExecutionException error) {
                    if (!capacityFailure(error)) throw error;
                    System.out.println("capacity");
                    return;
                }
                break;
            case "status":
            case "retry":
                System.out.println(ExportStatus.query(registry, args[3], args[0].equals("retry")));
                return;
            case "check":
                System.out.println(registry.valid(args[3]));
                return;
            case "revoke":
                registry.revoke();
                break;
            default:
                throw new IllegalArgumentException();
        }
        System.out.println("ok");
    }
}
