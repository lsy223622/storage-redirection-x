package org.srx.hook;

import android.net.Uri;
import java.util.ArrayList;
import java.util.Arrays;

final class ProjectionPatch {
  static final ProjectionPatch NONE = new ProjectionPatch(null);
  final String[] visibleColumns;

  private ProjectionPatch(String[] visibleColumns) {
    this.visibleColumns = visibleColumns;
  }

  static ProjectionPatch apply(Object[] rawArgs, Object[] actualArgs, boolean injectPendingMeta) {
    try {
      if (actualArgs == null || actualArgs.length < 2 ||
          !(actualArgs[1] instanceof String[]))
        return NONE;
      String[] projection = (String[])actualArgs[1];
      if (projection == null || projection.length == 0)
        return NONE;

      ArrayList<String> extra = new ArrayList<>(3);
      if (!hasPathColumn(projection) && hasIdColumn(projection))
        extra.add("_data");
      if (injectPendingMeta && isStandardMediaTableUri(actualArgs)) {
        if (!hasColumnIgnoreCase(projection, "owner_package_name"))
          extra.add("owner_package_name");
        if (!hasColumnIgnoreCase(projection, "is_pending"))
          extra.add("is_pending");
      }
      if (extra.isEmpty())
        return NONE;

      String[] patched = Arrays.copyOf(projection, projection.length + extra.size());
      for (int i = 0; i < extra.size(); i++)
        patched[projection.length + i] = extra.get(i);
      actualArgs[1] = patched;
      if (rawArgs != null && rawArgs.length == 1 && rawArgs[0] instanceof Object[]) {
        ((Object[])rawArgs[0])[1] = patched;
      } else if (rawArgs != null && rawArgs.length > 2) {
        rawArgs[2] = patched;
      }
      return new ProjectionPatch(projection);
    } catch (Throwable ignored) {
      return NONE;
    }
  }

  private static boolean isStandardMediaTableUri(Object[] actualArgs) {
    if (actualArgs.length == 0 || !(actualArgs[0] instanceof Uri))
      return false;
    Uri uri = (Uri)actualArgs[0];
    if (!"media".equals(uri.getAuthority()))
      return false;
    String path = uri.getPath();
    if (path == null || path.contains("/thumbnails"))
      return false;
    return path.contains("/images/media") || path.contains("/video/media") ||
        path.contains("/audio/media") || path.contains("/downloads") ||
        path.contains("/file");
  }

  private static boolean hasPathColumn(String[] columns) {
    for (String column : columns) {
      if ("_data".equals(column) || "data".equalsIgnoreCase(column))
        return true;
    }
    return false;
  }

  private static boolean hasIdColumn(String[] columns) {
    return hasColumnIgnoreCase(columns, "_id");
  }

  private static boolean hasColumnIgnoreCase(String[] columns, String target) {
    for (String column : columns) {
      if (target.equalsIgnoreCase(column))
        return true;
    }
    return false;
  }
}
