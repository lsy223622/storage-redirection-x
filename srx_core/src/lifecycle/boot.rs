// 启动摘要：在常驻系统代写进程首次初始化时记录一次模块状态，避免 zygote 写磁盘 marker。
use crate::config::SettingsHub;
use std::sync::atomic::{AtomicBool, Ordering};

static BOOT_SUMMARY_LOGGED: AtomicBool = AtomicBool::new(false);

pub fn log_boot_summary_once() {
    if BOOT_SUMMARY_LOGGED.swap(true, Ordering::AcqRel) {
        return;
    }

    let settings = SettingsHub::instance();
    let is_file_monitor_enabled = settings.is_file_monitor_enabled();
    let app_count = settings.get_app_count();

    log::info!(
        "boot ok monitor={} apps={}",
        is_file_monitor_enabled,
        app_count
    );
}
