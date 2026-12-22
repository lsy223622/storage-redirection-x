ensure_log_files() {
  touch "$RUNNING_LOG_FILE" "$STATS_FILE"
  if [ ! -s "$STATS_FILE" ]; then
    echo "0" > "$STATS_FILE"
  fi
  chmod 666 "$RUNNING_LOG_FILE" "$STATS_FILE"
}

now_epoch_seconds() {
  date '+%s' 2>/dev/null || echo 0
}

stop_background_process() {
  target_pid="$1"
  if [ -z "$target_pid" ] || ! kill -0 "$target_pid" 2>/dev/null; then
    return 0
  fi

  children_file="/proc/$target_pid/task/$target_pid/children"
  if [ -r "$children_file" ]; then
    for child_pid in $(cat "$children_file" 2>/dev/null); do
      stop_background_process "$child_pid"
    done
  fi
  kill "$target_pid" 2>/dev/null
  wait "$target_pid" 2>/dev/null
}

stop_collector_by_pid_file() {
  pid_file="$1"
  if [ ! -f "$pid_file" ]; then
    return 0
  fi

  pid=$(cat "$pid_file" 2>/dev/null)
  stop_background_process "$pid"
  rm -f "$pid_file"
}

refresh_uid_map() (
  # 包事件、配置事件和开机任务共用临时文件，串行生成并发布。
  flock -x 9 || return 1
  force_refresh="$1"
  now_sec=$(now_epoch_seconds)
  last_sec=$(cat "$UID_MAP_LAST_REFRESH_FILE" 2>/dev/null)
  last_sec=${last_sec:-0}
  if [ "$force_refresh" != "force" ] && [ -f "$SYSTEM_WRITER_UIDS_FILE" ] && [ $((now_sec - last_sec)) -lt 60 ]; then
    return 0
  fi

  tmp_uids_file="${SYSTEM_WRITER_UIDS_FILE}.tmp"

  {
    echo "# package:uid"
    cmd package list packages -U 2>/dev/null |
      sed -n 's/^package:\([^ ]*\).* uid:\([0-9][0-9]*\).*/\1:\2/p' |
      sort -u
  } > "$tmp_uids_file"

  entry_count=$(grep -c '^[^#].*:[0-9][0-9]*$' "$tmp_uids_file" 2>/dev/null)
  if [ "$entry_count" -gt 0 ]; then
    if cmp -s "$tmp_uids_file" "$SYSTEM_WRITER_UIDS_FILE"; then
      rm -f "$tmp_uids_file"
    else
      chmod 644 "$tmp_uids_file" && mv "$tmp_uids_file" "$SYSTEM_WRITER_UIDS_FILE" || return 1
    fi
    echo "$now_sec" > "$UID_MAP_LAST_REFRESH_FILE"
  else
    rm -f "$tmp_uids_file"
  fi
) 9<"$CONFIG_DIR"
