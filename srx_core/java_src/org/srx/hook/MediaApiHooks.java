package org.srx.hook;

import android.content.ContentProvider;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.CancellationSignal;
import android.os.Process;
import android.util.Log;
import java.io.File;
import java.io.FileNotFoundException;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;

// 拦截 MediaProvider 的非 query URI 直读/元数据入口，并隔离内部 queryForSingleItem 重入。
public final class MediaApiHooks extends Hooker {
  private static final int ANDROID_APP_UID_START = 10000;
  private static final HashSet<String> HOOKED_MEDIA_API_METHODS = new HashSet<>();
  private static final HashSet<String> HOOKED_INTERNAL_METHODS = new HashSet<>();
  private static final Map<Class<?>, Method> SINGLE_ITEM_RESOLVERS = new HashMap<>();
  private static final ThreadLocal<Integer> MEDIA_API_DEPTH = new ThreadLocal<>();
  private static final ThreadLocal<Integer> PROVIDER_INTERNAL_DEPTH = new ThreadLocal<>();
  private static int DENIED_LOG_COUNT;
  private static int READONLY_LOG_COUNT;

  private static final class ItemMetadata {
    final String path;
    final String ownerPackage;
    final boolean isPending;

    ItemMetadata(String path, String ownerPackage, boolean isPending) {
      this.path = path;
      this.ownerPackage = ownerPackage;
      this.isPending = isPending;
    }
  }

  private final String methodName;

  private MediaApiHooks(String methodName) {
    this.methodName = methodName;
  }

  static synchronized void installOn(Class<?> providerClass) {
    installMediaApiMethods(providerClass);
    installProviderInternalMethods(providerClass);
  }

  static boolean isInternalCall() {
    return depthOf(MEDIA_API_DEPTH) > 0 || depthOf(PROVIDER_INTERNAL_DEPTH) > 0;
  }

  static boolean isOwnedByCaller(Object receiver, int callerUid, String ownerPackage) {
    if (ownerPackage == null || ownerPackage.isEmpty() || !(receiver instanceof ContentProvider))
      return false;
    Context context = ((ContentProvider) receiver).getContext();
    if (context == null)
      return false;
    String[] packages = context.getPackageManager().getPackagesForUid(callerUid);
    if (packages == null)
      return false;
    for (String pkg : packages) {
      if (ownerPackage.equals(pkg))
        return true;
    }
    return false;
  }

  // FileMonitorHooks 已先挂接 MediaProvider#openFile，由其转发到此完成统一拦截。
  static void enforceOpenFile(Object receiver, Object[] rawArgs) throws FileNotFoundException {
    int depth = depthOf(MEDIA_API_DEPTH);
    if (depth > 0)
      return;
    int callerUid = Binder.getCallingUid();
    if (callerUid < ANDROID_APP_UID_START || callerUid == Process.myUid()
        || !Hooker.isCallerControlled(callerUid)) {
      return;
    }
    MEDIA_API_DEPTH.set(depth + 1);
    try {
      checkAccess("openFile", receiver, unwrapArgs(rawArgs), callerUid);
    } finally {
      if (depth == 0)
        MEDIA_API_DEPTH.remove();
      else
        MEDIA_API_DEPTH.set(depth);
    }
  }

  public Object mediaApiCallback(Object[] args) throws Throwable {
    int depth = depthOf(MEDIA_API_DEPTH);
    if (depth > 0)
      return callBackup(args);

    int callerUid = Binder.getCallingUid();
    if (callerUid < ANDROID_APP_UID_START || callerUid == Process.myUid()
        || !Hooker.isCallerControlled(callerUid)) {
      return callBackup(args);
    }

    MEDIA_API_DEPTH.set(depth + 1);
    try {
      if (!checkAccess(methodName, receiverFromArgs(args), unwrapArgs(args), callerUid))
        return null;
      return callBackup(args);
    } finally {
      if (depth == 0)
        MEDIA_API_DEPTH.remove();
      else
        MEDIA_API_DEPTH.set(depth);
    }
  }

  private static boolean checkAccess(
      String methodName, Object receiver, Object[] actualArgs, int callerUid)
      throws FileNotFoundException {
    Uri uri = firstUri(actualArgs);
    if (uri == null || !isItemUri(uri))
      return true;

    boolean isWrite = isWriteModeOpen(methodName, actualArgs);
    ItemMetadata meta = resolveItemMetadata(receiver, mediaUriForLookup(uri));
    if (meta == null || meta.path == null || meta.path.isEmpty()) {
      // 新建 IS_PENDING 行可能尚未落盘 _data，保留写打开交由 MediaProvider 校验。
      if (isWrite)
        return true;
      denyAccess(methodName, uri, callerUid, "unresolved_hidden");
      return false;
    }

    if (isWrite && Hooker.isReadOnlyPath(meta.path, callerUid)) {
      logReadOnly(methodName, uri, callerUid);
      throw new FileNotFoundException("Read-only redirected media: " + uri);
    }

    String rewritten = Hooker.filterPath(meta.path, callerUid, false);
    if (Hooker.HIDDEN_ROW_SENTINEL.equals(rewritten) || "".equals(rewritten)) {
      // 调用方刚 insert 出来的待写入行允许继续写打开，由后续原生重定向写入沙盒。
      if (isWrite && isOwnedByCaller(receiver, callerUid, meta.ownerPackage)
          && (meta.isPending || !new File(meta.path).exists())) {
        return true;
      }
      denyAccess(methodName, uri, callerUid, "hidden_path");
      return false;
    }
    return true;
  }

  public Object providerInternalCallback(Object[] args) throws Throwable {
    int depth = depthOf(PROVIDER_INTERNAL_DEPTH);
    if (depth > 0)
      return callBackup(args);

    PROVIDER_INTERNAL_DEPTH.set(depth + 1);
    try {
      return callBackup(args);
    } finally {
      if (depth == 0)
        PROVIDER_INTERNAL_DEPTH.remove();
      else
        PROVIDER_INTERNAL_DEPTH.set(depth);
    }
  }

  private static void installMediaApiMethods(Class<?> clazz) {
    try {
      for (Class<?> c = clazz; c != null; c = c.getSuperclass()) {
        for (Method method : c.getDeclaredMethods()) {
          String name = method.getName();
          if (!isMediaApiMethod(name))
            continue;
          String sig = describeMethodSignature(method);
          if (!HOOKED_MEDIA_API_METHODS.add(sig))
            continue;
          if (!Hooker.installCallback(method, new MediaApiHooks(name), "mediaApiCallback")) {
            HOOKED_MEDIA_API_METHODS.remove(sig);
            continue;
          }
          Log.i("SRX", "java hook media api ok " + sig);
        }
      }
    } catch (Throwable error) {
      Log.w("SRX", "java hook media api error " + clazz.getName(), error);
    }
  }

  private static void installProviderInternalMethods(Class<?> clazz) {
    try {
      for (Class<?> c = clazz; c != null; c = c.getSuperclass()) {
        for (Method method : c.getDeclaredMethods()) {
          String name = method.getName();
          if (!"queryForSingleItem".equals(name))
            continue;
          String sig = describeMethodSignature(method);
          if (!HOOKED_INTERNAL_METHODS.add(sig))
            continue;
          if (!Hooker.installCallback(method, new MediaApiHooks(name),
                                      "providerInternalCallback")) {
            HOOKED_INTERNAL_METHODS.remove(sig);
            continue;
          }
          Log.i("SRX", "java hook provider internal ok " + sig);
        }
      }
    } catch (Throwable error) {
      Log.w("SRX", "java hook provider internal error " + clazz.getName(), error);
    }
  }

  private static boolean isMediaApiMethod(String name) {
    return "getType".equals(name) ||
        "getStreamTypes".equals(name) ||
        "canonicalize".equals(name) ||
        "uncanonicalize".equals(name) ||
        "openFile".equals(name) ||
        "openAssetFile".equals(name) ||
        "openTypedAssetFile".equals(name) ||
        "loadThumbnail".equals(name);
  }

  private static Object denyAccess(String methodName, Uri uri, int callerUid, String reason)
      throws FileNotFoundException {
    logDenied(methodName, uri, callerUid, reason);
    if ("canonicalize".equals(methodName) ||
        "uncanonicalize".equals(methodName) ||
        "getType".equals(methodName) ||
        "getStreamTypes".equals(methodName)) {
      return null;
    }
    throw new FileNotFoundException("No item at " + uri);
  }

  private static boolean isWriteModeOpen(String methodName, Object[] actualArgs) {
    if (!"openFile".equals(methodName) &&
        !"openAssetFile".equals(methodName) &&
        !"openTypedAssetFile".equals(methodName)) {
      return false;
    }
    if (actualArgs == null)
      return false;
    for (Object arg : actualArgs) {
      if (!(arg instanceof String))
        continue;
      String mode = (String) arg;
      if (mode.indexOf('w') >= 0 || mode.indexOf('a') >= 0 ||
          mode.indexOf('+') >= 0 || mode.indexOf('t') >= 0) {
        return true;
      }
    }
    return false;
  }

  private static int depthOf(ThreadLocal<Integer> holder) {
    Integer depth = holder.get();
    return depth == null ? 0 : depth;
  }

  private static Object receiverFromArgs(Object[] args) {
    if (args == null || args.length == 0)
      return null;
    if (args.length == 1 && args[0] instanceof Object[]) {
      Object[] nested = (Object[]) args[0];
      return nested.length == 0 ? null : nested[0];
    }
    return args[0];
  }

  private static Object[] unwrapArgs(Object[] args) {
    if (args == null || args.length == 0)
      return args;
    if (args.length == 1 && args[0] instanceof Object[])
      return (Object[]) args[0];
    Object[] actual = new Object[args.length - 1];
    if (actual.length > 0)
      System.arraycopy(args, 1, actual, 0, actual.length);
    return actual;
  }

  private static Uri firstUri(Object[] args) {
    if (args == null)
      return null;
    for (Object arg : args) {
      if (arg instanceof Uri)
        return (Uri) arg;
    }
    return null;
  }

  private static boolean isItemUri(Uri uri) {
    String last = uri.getLastPathSegment();
    if (last == null || last.isEmpty())
      return false;
    for (int i = 0; i < last.length(); i++) {
      if (!Character.isDigit(last.charAt(i)))
        return false;
    }
    return true;
  }

  private static Uri mediaUriForLookup(Uri uri) {
    String path = uri.getPath();
    if (path == null)
      return uri;
    int marker = path.lastIndexOf("/thumbnails/");
    if (marker < 0)
      return uri;
    return uri.buildUpon()
        .path(path.substring(0, marker) + "/media/" +
              path.substring(marker + "/thumbnails/".length()))
        .build();
  }

  private static ItemMetadata resolveItemMetadata(Object receiver, Uri uri) {
    if (receiver == null || uri == null)
      return null;
    Method resolver = singleItemResolver(receiver.getClass());
    if (resolver == null)
      return null;
    Cursor cursor = null;
    try {
      cursor = (Cursor) resolver.invoke(
          receiver, uri, new String[] {"_data", "owner_package_name", "is_pending"},
          null, null, (CancellationSignal) null);
      if (cursor == null || !cursor.moveToFirst())
        return null;
      int pathCol = cursor.getColumnIndex("_data");
      if (pathCol < 0)
        pathCol = 0;
      String path = cursor.isNull(pathCol) ? null : cursor.getString(pathCol);
      int ownerCol = cursor.getColumnIndex("owner_package_name");
      String owner = (ownerCol >= 0 && !cursor.isNull(ownerCol)) ? cursor.getString(ownerCol) : null;
      int pendingCol = cursor.getColumnIndex("is_pending");
      boolean isPending = pendingCol >= 0 && !cursor.isNull(pendingCol) && cursor.getLong(pendingCol) == 1L;
      return new ItemMetadata(path, owner, isPending);
    } catch (Throwable ignored) {
      return resolveStoragePathOnly(receiver, resolver, uri);
    } finally {
      if (cursor != null)
        cursor.close();
    }
  }

  private static ItemMetadata resolveStoragePathOnly(Object receiver, Method resolver, Uri uri) {
    Cursor cursor = null;
    try {
      cursor = (Cursor) resolver.invoke(receiver, uri, new String[] {"_data"},
                                        null, null, (CancellationSignal) null);
      if (cursor == null || !cursor.moveToFirst())
        return null;
      int column = cursor.getColumnIndex("_data");
      if (column < 0)
        column = 0;
      String path = cursor.isNull(column) ? null : cursor.getString(column);
      return new ItemMetadata(path, null, false);
    } catch (Throwable ignored) {
      return null;
    } finally {
      if (cursor != null)
        cursor.close();
    }
  }

  private static synchronized Method singleItemResolver(Class<?> clazz) {
    if (SINGLE_ITEM_RESOLVERS.containsKey(clazz))
      return SINGLE_ITEM_RESOLVERS.get(clazz);
    for (Class<?> c = clazz; c != null; c = c.getSuperclass()) {
      for (Method method : c.getDeclaredMethods()) {
        if (!"queryForSingleItem".equals(method.getName()))
          continue;
        Class<?>[] params = method.getParameterTypes();
        if (params.length != 5 || !Uri.class.equals(params[0]) ||
            !String[].class.equals(params[1]) ||
            !String.class.equals(params[2]) ||
            !String[].class.equals(params[3]) ||
            !CancellationSignal.class.equals(params[4])) {
          continue;
        }
        try {
          method.setAccessible(true);
        } catch (Throwable ignored) {
          continue;
        }
        SINGLE_ITEM_RESOLVERS.put(clazz, method);
        return method;
      }
    }
    SINGLE_ITEM_RESOLVERS.put(clazz, null);
    return null;
  }

  private static String describeMethodSignature(Method method) {
    StringBuilder sb = new StringBuilder();
    sb.append(method.getDeclaringClass().getName())
        .append('#')
        .append(method.getName())
        .append('(');
    Class<?>[] params = method.getParameterTypes();
    for (int i = 0; i < params.length; i++) {
      if (i > 0)
        sb.append(',');
      sb.append(params[i].getName());
    }
    sb.append(')');
    return sb.toString();
  }

  private static void logDenied(String method, Uri uri, int callerUid, String reason) {
    if (DENIED_LOG_COUNT >= 64)
      return;
    DENIED_LOG_COUNT++;
    Log.i("SRX", "java media api denied method=" + method +
                     " reason=" + reason + " caller_uid=" + callerUid + " uri=" + uri);
  }

  private static void logReadOnly(String method, Uri uri, int callerUid) {
    if (READONLY_LOG_COUNT >= 32)
      return;
    READONLY_LOG_COUNT++;
    Log.i("SRX", "java media api denied method=" + method +
                     " reason=readonly_write caller_uid=" + callerUid + " uri=" + uri);
  }
}
