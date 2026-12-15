#!/system/bin/sh

MODDIR=${0%/*}

LOGS_DIR="$MODDIR/logs"
CONFIG_DIR="$MODDIR/config"
SYSTEM_WRITER_UIDS_FILE="$CONFIG_DIR/system_writer_uids.list"
STATS_FILE="$MODDIR/stats"
BOOT_PENDING_FILE="$MODDIR/.boot_pending"
BOOT_OK_FILE="$MODDIR/.boot_ok"
BOOT_FAIL_COUNT_FILE="$MODDIR/.boot_fail_count"

mkdir -p "$LOGS_DIR"
chmod 755 "$LOGS_DIR"
mkdir -p "$CONFIG_DIR/apps"
chmod 755 "$CONFIG_DIR" "$CONFIG_DIR/apps"
if [ -f "$MODDIR/persistent_data.sh" ]; then
  . "$MODDIR/persistent_data.sh"
  prepare_persistent_stats "$MODDIR"
else
  touch "$STATS_FILE"
  chmod 666 "$STATS_FILE"
  if [ ! -s "$STATS_FILE" ]; then
    echo "0" > "$STATS_FILE"
  fi
fi

boot_id=""
if [ -r /proc/sys/kernel/random/boot_id ]; then
  boot_id=$(cat /proc/sys/kernel/random/boot_id 2>/dev/null)
fi

last_pending=""
if [ -f "$BOOT_PENDING_FILE" ]; then
  last_pending=$(cat "$BOOT_PENDING_FILE" 2>/dev/null)
fi

last_ok=""
if [ -f "$BOOT_OK_FILE" ]; then
  last_ok=$(cat "$BOOT_OK_FILE" 2>/dev/null)
fi

if [ -n "$last_pending" ] && [ "$last_pending" != "$boot_id" ] && [ "$last_pending" != "$last_ok" ]; then
  fail_count=0
  if [ -f "$BOOT_FAIL_COUNT_FILE" ]; then
    fail_count=$(cat "$BOOT_FAIL_COUNT_FILE" 2>/dev/null || echo 0)
  fi
  if [ "$fail_count" -ge 1 ]; then
    touch "$MODDIR/disable"
    rm -f "$BOOT_PENDING_FILE" "$BOOT_FAIL_COUNT_FILE"
    exit 0
  else
    echo "$((fail_count + 1))" > "$BOOT_FAIL_COUNT_FILE"
  fi
fi

if [ -n "$boot_id" ]; then
  echo "$boot_id" > "$BOOT_PENDING_FILE"
else
  echo "unknown" > "$BOOT_PENDING_FILE"
fi

# 清理历史启动 marker，避免 logs 目录长期累积。
if [ -d "$LOGS_DIR" ]; then
  for marker_path in "$LOGS_DIR"/boot_*.marker; do
    [ -e "$marker_path" ] || break
    marker_name="${marker_path##*/}"
    if [ -n "$boot_id" ] && [ "$marker_name" = "boot_${boot_id}.marker" ]; then
      continue
    fi
    rm -f "$marker_path"
  done
fi

# 构建全量包名到 UID 映射，供系统代写按调用方识别配置使用。
tmp_uids_file="${SYSTEM_WRITER_UIDS_FILE}.tmp"

{
  echo "# package:uid"
  cmd package list packages -U 2>/dev/null |
    sed -n 's/^package:\([^ ]*\).* uid:\([0-9][0-9]*\).*/\1:\2/p' |
    sort -u
} > "$tmp_uids_file"

entry_count=$(grep -c '^[^#].*:[0-9][0-9]*$' "$tmp_uids_file" 2>/dev/null)
if [ "$entry_count" -gt 0 ]; then
  mv "$tmp_uids_file" "$SYSTEM_WRITER_UIDS_FILE"
  chmod 644 "$SYSTEM_WRITER_UIDS_FILE"
else
  rm -f "$tmp_uids_file"
fi

# 路径映射字段重命名迁移：current_path/target_path → request_path/final_path
MAPPING_MIGRATION_MARKER="$MODDIR/.mapping_fields_v1"
APPS_DIR="$CONFIG_DIR/apps"
if [ ! -f "$MAPPING_MIGRATION_MARKER" ] && [ -d "$APPS_DIR" ]; then
  for cfg in "$APPS_DIR"/*.json; do
    [ -f "$cfg" ] || continue
    if grep -q '"current_path"\|"target_path"' "$cfg" 2>/dev/null; then
      tmp_cfg="${cfg}.tmp"
      sed -e 's/"current_path"/"request_path"/g' \
          -e 's/"target_path"/"final_path"/g' \
          "$cfg" > "$tmp_cfg" && mv "$tmp_cfg" "$cfg"
    fi
  done
  touch "$MAPPING_MIGRATION_MARKER"
fi

# 日志 socket 抽象名每次开机随机生成且仅 root 可读，放在模块 logs 目录，不在 /dev 创建可见目录。
LOGD_SOCKET_NAME_FILE="$LOGS_DIR/.logd_socket"
tr -d '-' < /proc/sys/kernel/random/uuid > "$LOGD_SOCKET_NAME_FILE"
chmod 600 "$LOGD_SOCKET_NAME_FILE"

# 确保配置文件对预打开 dirfd 的系统代写进程可读。
chmod 755 "$CONFIG_DIR" "$APPS_DIR" 2>/dev/null
[ -f "$CONFIG_DIR/global.json" ] && chmod 644 "$CONFIG_DIR/global.json" 2>/dev/null
[ -f "$SYSTEM_WRITER_UIDS_FILE" ] && chmod 644 "$SYSTEM_WRITER_UIDS_FILE" 2>/dev/null
if [ -d "$APPS_DIR" ]; then
  chmod 644 "$APPS_DIR"/*.json 2>/dev/null
fi
