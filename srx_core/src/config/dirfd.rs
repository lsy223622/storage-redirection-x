// 基于预打开目录 fd 的配置访问，使系统代写进程降权后无需穿越 /data/adb。
use libc::{
    AT_SYMLINK_NOFOLLOW, F_DUPFD_CLOEXEC, O_CLOEXEC, O_DIRECTORY, O_RDONLY, SEEK_SET, c_int,
    closedir, fcntl, fdopendir, fstatat, lseek, open, openat, readdir, stat,
};
use std::ffi::{CStr, CString};
use std::fs::{self, File};
use std::io;
use std::os::fd::FromRawFd;
use std::sync::Mutex;
use std::sync::atomic::{AtomicI32, Ordering};

const HIGH_FD_MIN: c_int = 256;

static CONFIG_DIR_FD: AtomicI32 = AtomicI32::new(-1);
static APPS_DIR_FD: AtomicI32 = AtomicI32::new(-1);
static APPS_DIR_SCAN_LOCK: Mutex<()> = Mutex::new(());

// 在 pre_app_specialize（root 权限）打开配置与 apps 目录 fd，返回待豁免的 fd 列表。
pub fn init_for_writer(config_dir: &str) -> (i32, i32) {
    let config_fd = open_high_dir_fd(config_dir);
    let apps_dir = format!("{}/apps", config_dir);
    let apps_fd = open_high_dir_fd(&apps_dir);

    replace_atomic_fd(&CONFIG_DIR_FD, config_fd);
    replace_atomic_fd(&APPS_DIR_FD, apps_fd);

    if config_fd >= 0 && apps_fd >= 0 {
        log::info!(
            "config dirfd ready config_fd={} apps_fd={}",
            config_fd,
            apps_fd
        );
    } else {
        log::warn!(
            "config dirfd partial config_fd={} apps_fd={} dir={}",
            config_fd,
            apps_fd,
            config_dir
        );
    }

    (config_fd, apps_fd)
}

pub fn has_config_dir_fd() -> bool {
    CONFIG_DIR_FD.load(Ordering::Acquire) >= 0
}

pub fn is_apps_dir_ready(config_dir: &str) -> bool {
    if APPS_DIR_FD.load(Ordering::Acquire) >= 0 {
        return true;
    }
    fs::metadata(format!("{}/apps", config_dir))
        .map(|metadata| metadata.is_dir())
        .unwrap_or(false)
}

pub fn open_config_file(config_dir: &str, name: &str) -> io::Result<File> {
    let dir_fd = CONFIG_DIR_FD.load(Ordering::Acquire);
    if dir_fd >= 0 {
        return openat_readonly(dir_fd, name);
    }
    File::open(format!("{}/{}", config_dir, name))
}

pub fn open_app_file(config_dir: &str, file_name: &str) -> io::Result<File> {
    let dir_fd = APPS_DIR_FD.load(Ordering::Acquire);
    if dir_fd >= 0 {
        return openat_readonly(dir_fd, file_name);
    }
    File::open(format!("{}/apps/{}", config_dir, file_name))
}

pub fn stat_config_file(config_dir: &str, name: &str) -> Option<stat> {
    let dir_fd = CONFIG_DIR_FD.load(Ordering::Acquire);
    if dir_fd >= 0 {
        return fstatat_file(dir_fd, name);
    }
    stat_path(&format!("{}/{}", config_dir, name))
}

pub fn stat_app_file(config_dir: &str, file_name: &str) -> Option<stat> {
    let dir_fd = APPS_DIR_FD.load(Ordering::Acquire);
    if dir_fd >= 0 {
        return fstatat_file(dir_fd, file_name);
    }
    stat_path(&format!("{}/apps/{}", config_dir, file_name))
}

// 列出 apps 目录下全部 .json 文件名；apps 目录不可用时返回 None。
pub fn list_app_json_names(config_dir: &str) -> Option<Vec<String>> {
    let dir_fd = APPS_DIR_FD.load(Ordering::Acquire);
    if dir_fd >= 0 {
        return list_json_names_from_dirfd(dir_fd);
    }

    let apps_dir = format!("{}/apps", config_dir);
    let entries = fs::read_dir(&apps_dir).ok()?;
    let mut names = Vec::new();
    for entry in entries.flatten() {
        let name = entry.file_name().to_string_lossy().to_string();
        if name.ends_with(".json") && name.len() > ".json".len() {
            names.push(name);
        }
    }
    Some(names)
}

fn open_high_dir_fd(path: &str) -> i32 {
    let Ok(c_path) = CString::new(path) else {
        return -1;
    };
    let fd = unsafe { open(c_path.as_ptr(), O_RDONLY | O_DIRECTORY | O_CLOEXEC) };
    if fd < 0 {
        return -1;
    }
    let high_fd = unsafe { fcntl(fd, F_DUPFD_CLOEXEC, HIGH_FD_MIN) };
    if high_fd >= 0 {
        unsafe { libc::close(fd) };
        high_fd
    } else {
        fd
    }
}

fn replace_atomic_fd(slot: &AtomicI32, new_fd: i32) {
    let old_fd = slot.swap(new_fd, Ordering::AcqRel);
    if old_fd >= 0 && old_fd != new_fd {
        unsafe { libc::close(old_fd) };
    }
}

fn openat_readonly(dir_fd: c_int, name: &str) -> io::Result<File> {
    let c_name = CString::new(name)
        .map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "invalid file name"))?;
    let fd = unsafe { openat(dir_fd, c_name.as_ptr(), O_RDONLY | O_CLOEXEC) };
    if fd < 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(unsafe { File::from_raw_fd(fd) })
}

fn fstatat_file(dir_fd: c_int, name: &str) -> Option<stat> {
    let c_name = CString::new(name).ok()?;
    let mut st = std::mem::MaybeUninit::<stat>::uninit();
    let ret = unsafe {
        fstatat(
            dir_fd,
            c_name.as_ptr(),
            st.as_mut_ptr(),
            AT_SYMLINK_NOFOLLOW,
        )
    };
    if ret != 0 {
        return None;
    }
    Some(unsafe { st.assume_init() })
}

fn stat_path(path: &str) -> Option<stat> {
    let c_path = CString::new(path).ok()?;
    let mut st = std::mem::MaybeUninit::<stat>::uninit();
    let ret = unsafe { libc::stat(c_path.as_ptr(), st.as_mut_ptr()) };
    if ret != 0 {
        return None;
    }
    Some(unsafe { st.assume_init() })
}

fn list_json_names_from_dirfd(dir_fd: c_int) -> Option<Vec<String>> {
    // 串行化 dup + lseek + readdir，避免共享 open file description 偏移竞态。
    let _guard = APPS_DIR_SCAN_LOCK
        .lock()
        .unwrap_or_else(|err| err.into_inner());
    let dup_fd = unsafe { fcntl(dir_fd, F_DUPFD_CLOEXEC, 0) };
    if dup_fd < 0 {
        return None;
    }
    unsafe {
        let _ = lseek(dup_fd, 0, SEEK_SET);
    }

    let dir = unsafe { fdopendir(dup_fd) };
    if dir.is_null() {
        unsafe { libc::close(dup_fd) };
        return None;
    }

    let mut names = Vec::new();
    loop {
        let entry = unsafe { readdir(dir) };
        if entry.is_null() {
            break;
        }
        let name_cstr = unsafe { CStr::from_ptr((*entry).d_name.as_ptr()) };
        let Ok(name) = name_cstr.to_str() else {
            continue;
        };
        if name.ends_with(".json") && name.len() > ".json".len() {
            names.push(name.to_string());
        }
    }

    unsafe { closedir(dir) };
    Some(names)
}
