use super::dirfd;
use crate::platform::paths;
use std::sync::atomic::{AtomicU64, Ordering};

const FNV_OFFSET_BASIS: u64 = 1469598103934665603;
const FNV_PRIME: u64 = 1099511628211;
const FINGERPRINT_SLOW_MS: i64 = 10;

static LAST_LOGGED_SUMMARY_FP: AtomicU64 = AtomicU64::new(0);

pub fn compute_config_fingerprint(config_dir: &str) -> u64 {
    let started_ms = paths::monotonic_ms();
    let mut hash = FNV_OFFSET_BASIS;
    hash = fnv_update_str(hash, "srx_config_v2");
    hash = add_stat_entry(
        hash,
        "global.json",
        dirfd::stat_config_file(config_dir, "global.json"),
    );

    let Some(mut file_names) = dirfd::list_app_json_names(config_dir) else {
        hash = fnv_update_str(hash, "apps_dir_missing");
        log_config_fingerprint_perf(config_dir, 0, started_ms, hash);
        return hash;
    };

    file_names.sort();
    hash = fnv_update_u64(hash, file_names.len() as u64);
    let app_count = file_names.len();
    for file_name in &file_names {
        let stat_entry = dirfd::stat_app_file(config_dir, file_name);
        hash = add_stat_entry(hash, file_name, stat_entry);
    }

    log_config_fingerprint_perf(config_dir, app_count, started_ms, hash);
    hash
}

// 进程内按指纹去重摘要日志，避免 zygote 向模块 logs 目录写入 marker 文件。
pub fn should_log_config_summary_once(config_dir: &str) -> bool {
    let fingerprint = compute_config_fingerprint(config_dir);
    let previous = LAST_LOGGED_SUMMARY_FP.swap(fingerprint, Ordering::AcqRel);
    previous != fingerprint
}

fn add_stat_entry(mut hash: u64, key: &str, st: Option<libc::stat>) -> u64 {
    hash = fnv_update_str(hash, key);
    let Some(st) = st else {
        return fnv_update_u64(hash, 0);
    };

    hash = fnv_update_i64(hash, st.st_mtime);
    hash = fnv_update_i64(hash, st.st_mtime_nsec);
    hash = fnv_update_i64(hash, st.st_size);
    hash
}

fn fnv_update_str(hash: u64, value: &str) -> u64 {
    let bytes = value.as_bytes();
    fnv_update(hash, bytes)
}

fn fnv_update_u64(hash: u64, value: u64) -> u64 {
    fnv_update(hash, &value.to_le_bytes())
}

fn fnv_update_i64(hash: u64, value: i64) -> u64 {
    fnv_update(hash, &value.to_le_bytes())
}

fn fnv_update(mut hash: u64, bytes: &[u8]) -> u64 {
    for &b in bytes {
        hash ^= b as u64;
        hash = hash.wrapping_mul(FNV_PRIME);
    }
    hash
}

fn log_config_fingerprint_perf(config_dir: &str, app_count: usize, started_ms: i64, hash: u64) {
    let elapsed_ms = paths::monotonic_ms().saturating_sub(started_ms);
    if elapsed_ms >= FINGERPRINT_SLOW_MS || app_count >= 100 {
        log::info!(
            "perf config fingerprint dir={} apps={} ms={} fp={:x}",
            config_dir,
            app_count,
            elapsed_ms,
            hash
        );
    }
}
