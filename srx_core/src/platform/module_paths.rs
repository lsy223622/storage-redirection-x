pub const CONFIG_DIR: &str = "/data/adb/modules/storage.redirect.x/config";
pub const SYSTEM_WRITER_UIDS_FILE_NAME: &str = "system_writer_uids.list";
// 每次开机由 post-fs-data 随机生成的日志 socket 抽象名，置于模块 logs 目录且仅 root 可读
pub const LOGD_SOCKET_NAME_FILE: &str = "/data/adb/modules/storage.redirect.x/logs/.logd_socket";
pub const LOG_DIR: &str = "/data/adb/modules/storage.redirect.x/logs";
