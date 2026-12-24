package org.srx.hook;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Process;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Log;
import java.util.LinkedHashMap;
import java.util.Map;

// 只在 Root 登记的授权期间跟踪单项插入、写打开和解除 pending。
final class MediaPublication {
  static final String METHOD = "org.srx.EXPORT_PUBLICATIONS";
  private static final Map<String, Watch> watches = new LinkedHashMap<>();
  private static final int LIMIT = 64;

  private static <K, V> void remember(Map<K, V> entries, K key, V value) {
    // 同一项重新发布时刷新顺序，只有新增项超出容量才淘汰最早的凭据。
    entries.remove(key);
    entries.put(key, value);
    if (entries.size() > LIMIT) entries.remove(entries.keySet().iterator().next());
  }

  private static final class Watch {
    final String source, grant;
    final int uid;
    long until;
    final Map<Uri, Pending> pending = new LinkedHashMap<>();
    final Map<String, String> published = new LinkedHashMap<>();

    Watch(Bundle request) {
      source = request.getString("source");
      grant = request.getString("grant");
      uid = request.getInt("uid");
    }
  }

  private static final class Pending {
    final String temporary, path;
    StructStat opened;

    Pending(String temporary, String path) {
      this.temporary = temporary;
      this.path = path;
    }
  }

  static synchronized Bundle exchange(Bundle request) {
    if (Binder.getCallingUid() != 0)
      throw new SecurityException("Root required");
    long now = SystemClock.elapsedRealtime();
    watches.values().removeIf(w -> w.until < now);
    String key = request.getString("client") + "/" + request.getString("source");
    Watch w = watches.get(key);
    Bundle result = new Bundle();
    if (request.getBoolean("remove")) {
      watches.remove(key);
      return result;
    }
    if (w == null || !w.grant.equals(request.getString("grant")) || w.uid != request.getInt("uid")) {
      w = new Watch(request);
      watches.put(key, w);
    }
    w.until = now + 300000;
    result.putInt("provider", Process.myUid());

    Bundle versions = new Bundle();
    for (Map.Entry<String, String> e : w.published.entrySet())
      versions.putString(e.getKey(), e.getValue());
    result.putBundle("versions", versions);
    return result;
  }

  static synchronized boolean active(int uid) {
    for (Watch w : watches.values())
      if (w.uid == uid && w.until >= SystemClock.elapsedRealtime()) return true;
    return false;
  }

  private static synchronized Watch watch(int uid, String name) {
    for (Watch w : watches.values())
      if (w.uid == uid && w.source.equals(name) && w.until >= SystemClock.elapsedRealtime()) return w;
    return null;
  }

  private final Watch watch;
  private final Uri uri;
  private final Pending pending;

  private MediaPublication(Watch watch, Uri uri, Pending pending) {
    this.watch = watch;
    this.uri = uri;
    this.pending = pending;
  }

  // 单项解除 pending 时常只传状态，目录只能取自调用方自己的待发布行。
  static String releaseParent(ContentProvider provider, int uid, Uri uri, MediaPublication change) {
    if (uid / 100000 != 0 || uri == null || !"media".equals(uri.getAuthority())
        || uri.getPathSegments().isEmpty()) return null;
    String volume = uri.getPathSegments().get(0);
    if (!"external_primary".equals(volume) && !"external".equals(volume)) return null;
    String item = uri.getLastPathSegment();
    if (item == null || !android.text.TextUtils.isDigitsOnly(item)) return null;
    try {
      Pending p = change != null ? change.pending : row(provider, provider.getCallingPackage(), uri);
      if (p == null) return null;
      return "/storage/emulated/0/" + p.path.substring(0, p.path.lastIndexOf('/'));
    } catch (RuntimeException error) {
      Log.w("SRXExport", "Cannot resolve pending directory");
      return null;
    }
  }

  private static String root(String source) {
    return "/storage/emulated/0/Android/data/" + source + "/sdcard/";
  }

  private static Pending row(ContentProvider provider, String source, Uri uri) {
    if (source == null) return null;
    String root = root(source);
    String[] columns = {"_data", "owner_package_name", "is_pending", "_display_name", "relative_path"};
    try (Cursor c = provider.query(uri, columns, null, null, null)) {
      if (c == null || !c.moveToFirst() || !source.equals(c.getString(1)) || c.getInt(2) != 1)
        return null;
      String data = c.getString(0);
      String name = c.getString(3);
      String dir = c.getString(4);
      if (data == null || name == null || dir == null || !dir.endsWith("/") || dir.startsWith("/")
          || name.contains("/") || name.startsWith(".") || dir.contains("..") || dir.startsWith("Android/"))
        return null;
      String temp = data.substring(data.lastIndexOf('/') + 1);
      if (!temp.startsWith(".pending-") || !temp.endsWith("-" + name)
          || !(data.equals("/storage/emulated/0/" + dir + temp) || data.equals(root + dir + temp)))
        return null;
      return new Pending(root + dir + temp, dir + name);
    }
  }

  static MediaPublication begin(ContentProvider provider, int uid, String kind, Uri uri, ContentValues values) {
    try {
      if (values == null || !values.containsKey("is_pending") || uri == null
          || !"media".equals(uri.getAuthority()) || uri.getPathSegments().isEmpty())
        return null;
      String volume = uri.getPathSegments().get(0);
      if (!volume.equals("external_primary") && !volume.equals("external")) return null;
      Watch w = watch(uid, provider.getCallingPackage());
      if (w == null) return null;
      Integer flag = values.getAsInteger("is_pending");
      if (flag == null) return null;
      if (kind.equals("media_insert") && flag == 1)
        return new MediaPublication(w, null, null);
      if (!kind.equals("media_update") || flag != 0) return null;
      Pending p;
      synchronized (MediaPublication.class) {
        p = w.pending.remove(uri);
        if (p == null || p.opened == null) return null;
      }
      Pending current = row(provider, w.source, uri);
      if (current == null || !p.temporary.equals(current.temporary) || !p.path.equals(current.path)
          || !same(p.opened, Os.lstat(p.temporary))) return null;
      return new MediaPublication(w, uri, p);
    } catch (RuntimeException | ErrnoException error) {
      Log.w("SRXExport", "Cannot verify pending item");
      return null;
    }
  }

  static MediaPublication opening(ContentProvider provider, int uid, Uri uri) {
    if (!active(uid)) return null;
    try {
      Watch w = watch(uid, provider.getCallingPackage());
      if (w == null) return null;
      synchronized (MediaPublication.class) {
        Pending p = w.pending.get(uri);
        if (p == null || p.opened != null) return null;
      }
      Pending current = row(provider, w.source, uri);
      if (current == null) return null;
      try {
        Os.lstat(current.temporary);
        return null;
      } catch (ErrnoException missing) {
        if (missing.errno != OsConstants.ENOENT) return null;
      }
      return new MediaPublication(w, uri, current);
    } catch (RuntimeException error) {
      Log.w("SRXExport", "Cannot verify pending row");
      return null;
    }
  }

  void opened() {
    try {
      StructStat s = Os.lstat(pending.temporary);
      if (s.st_uid != Process.myUid() || s.st_nlink != 1 || !OsConstants.S_ISREG(s.st_mode)) return;
      synchronized (MediaPublication.class) {
        Pending first = watch.pending.get(uri);
        if (first != null && first.opened == null) {
          pending.opened = s;
          watch.pending.put(uri, pending);
        }
      }
    } catch (RuntimeException | ErrnoException error) {
      Log.w("SRXExport", "Cannot verify opened item");
    }
  }

  private static boolean same(StructStat first, StructStat next) {
    return first.st_dev == next.st_dev && first.st_ino == next.st_ino && next.st_nlink == 1
        && OsConstants.S_ISREG(next.st_mode) && next.st_uid == Process.myUid();
  }

  void finish(Object result) {
    try {
      if (uri == null && result instanceof Uri) {
        Uri item = (Uri) result;
        // insert 时物理文件尚未创建，成功写打开后才绑定实际节点。
        Pending p = new Pending(null, null);
        synchronized (MediaPublication.class) {
          remember(watch.pending, item, p);
        }
      } else if (pending != null && Integer.valueOf(1).equals(result)) {
        StructStat s = Os.lstat(root(watch.source) + pending.path);
        if (!same(pending.opened, s) || s.st_size <= 0) return;
        String version = s.st_dev + ":" + s.st_ino + ":" + s.st_size + ":" + s.st_mtim.tv_sec
            + ":" + s.st_mtim.tv_nsec + ":" + s.st_ctim.tv_sec + ":" + s.st_ctim.tv_nsec;
        synchronized (MediaPublication.class) {
          remember(watch.published, pending.path, version);
        }
      }
    } catch (RuntimeException | ErrnoException error) {
      Log.w("SRXExport", "Cannot confirm publication");
    }
  }
}
