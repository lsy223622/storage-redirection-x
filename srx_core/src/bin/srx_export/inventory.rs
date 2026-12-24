use crate::model::{Change, Conflict, Document, Filter, MediaType, valid_path};
use crate::preview::{Isolation, Routes, Sample, evaluate};
use serde_json::{Value, json};
use std::fs::{File, OpenOptions};
use std::io;
use std::os::fd::AsRawFd;
use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
use std::path::Path;

fn child(dir: &File, name: &str) -> io::Result<File> {
    OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_PATH | libc::O_NOFOLLOW)
        .open(format!("/proc/self/fd/{}/{name}", dir.as_raw_fd()))
}

// 不支持文件代次时沿用整段授权内排除原 inode 的策略。
fn generation(parent: &File, name: &str, meta: &std::fs::Metadata) -> io::Result<Option<u32>> {
    let node = child(parent, name)?;
    let current = node.metadata()?;
    if !current.is_file()
        || current.dev() != meta.dev()
        || current.ino() != meta.ino()
        || current.uid() != meta.uid()
        || current.nlink() != 1
    {
        return Err(io::Error::other("file_changed"));
    }
    let file = File::open(format!("/proc/self/fd/{}", node.as_raw_fd()))?;
    let mut value: libc::c_long = 0;
    if unsafe { libc::ioctl(file.as_raw_fd(), libc::FS_IOC_GETVERSION, &mut value) } != 0 {
        return Ok(None);
    }
    Ok(Some(value as u32))
}

fn scan(
    root: &str,
    recursive: bool,
    uid: u32,
    provider: Option<u32>,
    tracked: Option<&std::collections::HashMap<u64, i64>>,
) -> io::Result<Vec<Value>> {
    let mut dir = File::open("/")?;
    for part in root.split('/') {
        dir = match child(&dir, part) {
            Ok(next) if next.metadata()?.is_dir() => next,
            Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(Vec::new()),
            _ => return Err(io::Error::other("invalid_root")),
        };
    }
    let device = dir.metadata()?.dev();
    let mut stack = vec![(dir, String::new())];
    let mut files = Vec::new();
    let mut entries = 0;
    while let Some((parent, prefix)) = stack.pop() {
        for entry in std::fs::read_dir(format!("/proc/self/fd/{}", parent.as_raw_fd()))? {
            entries += 1;
            if entries > 4096 {
                return Err(io::Error::other("inventory_limit"));
            }
            let entry = entry?;
            let name = entry
                .file_name()
                .into_string()
                .map_err(|_| io::Error::other("encoding"))?;
            let m = entry.metadata()?;
            if m.dev() != device {
                continue;
            }
            let path = format!("{prefix}{name}");
            if m.is_dir() && recursive {
                let directory = child(&parent, &name)?;
                let current = directory.metadata()?;
                if current.dev() != device || current.ino() != m.ino() || !current.is_dir() {
                    return Err(io::Error::other("directory_changed"));
                }
                stack.push((directory, format!("{path}/")));
            } else if m.is_file()
                && m.nlink() == 1
                && (m.uid() == uid || Some(m.uid()) == provider)
                && m.size() > 0
            {
                let modified = m.mtime() * 1000 + m.mtime_nsec() / 1_000_000;
                let mut file = json!({
                    "path":path, "inode":m.ino(), "modified":modified,
                    "version":format!("{}:{}:{}:{}:{}:{}:{}",m.dev(),m.ino(),m.size(),m.mtime(),m.mtime_nsec(),m.ctime(),m.ctime_nsec())
                });
                if m.uid() != uid {
                    file["provider"] = json!(m.uid());
                }
                let tracked_file = tracked.is_none_or(|inodes| {
                    inodes.get(&m.ino()).is_some_and(|since| modified > *since)
                });
                if m.uid() == uid
                    && tracked_file
                    && let Some(value) = generation(&parent, &name, &m)?
                {
                    file["generation"] = json!(value);
                }
                files.push(file);
            }
        }
    }
    Ok(files)
}

// 后缀仅选择待核验的类型，交付前检查文件头，发布前由 Android 解析实际内容。
fn media_hint(path: &str) -> (MediaType, &'static str) {
    let ext = path.rsplit_once('.').map_or("", |(_, ext)| ext);
    match ext.to_ascii_lowercase().as_str() {
        "jpg" | "jpeg" => (MediaType::Image, "image/jpeg"),
        "png" => (MediaType::Image, "image/png"),
        "gif" => (MediaType::Image, "image/gif"),
        "webp" => (MediaType::Image, "image/webp"),
        "mp4" => (MediaType::Video, "video/mp4"),
        "webm" => (MediaType::Video, "video/webm"),
        "mp3" => (MediaType::Audio, "audio/mpeg"),
        "m4a" => (MediaType::Audio, "audio/mp4"),
        "flac" => (MediaType::Audio, "audio/flac"),
        "wav" => (MediaType::Audio, "audio/x-wav"),
        _ => (MediaType::Other, ""),
    }
}

pub fn inventory(
    doc: Document,
    config: Isolation,
    uid: u32,
    tracked: Option<std::collections::HashMap<u64, i64>>,
    provider: Option<u32>,
    publications: std::collections::HashMap<String, String>,
) -> Result<Value, String> {
    if unsafe { libc::geteuid() } != 0 || !config.enabled || config.package_name != doc.package_name
    {
        return Err("isolation_required".into());
    }
    let baseline = tracked.is_none();
    let provider =
        provider.filter(|p| !baseline && (10000..20000).contains(p) && !publications.is_empty());
    let rules = doc.compile()?;
    let routes = Routes::new(config)?;
    if baseline {
        check_mounts(&doc, &routes, uid).map_err(|e| e.to_string())?;
    }
    let mut seen = std::collections::HashSet::new();
    let mut candidates = Vec::new();
    for rule in doc
        .users
        .primary
        .export_rules
        .iter()
        .filter(|rule| rule.enabled)
    {
        if matches!(&rule.filter, Some(Filter::MediaType{values}) if values.contains(&MediaType::Other))
            || routes.conflict(&rule.source).is_some()
        {
            return Err("unsupported_delivery".into());
        }
        let root = format!(
            "data/media/0/Android/data/{}/sdcard/{}",
            doc.package_name, rule.source
        );
        for mut file in scan(&root, rule.recursive, uid, provider, tracked.as_ref())
            .map_err(|e| e.to_string())?
        {
            let path = format!("{}/{}", rule.source, file["path"].as_str().ok_or("path")?);
            if file.get("provider").is_some()
                && publications.get(&path).map(String::as_str) != file["version"].as_str()
            {
                continue;
            }
            if !seen.insert(path.clone()) {
                continue;
            }
            if seen.len() > 4096 {
                return Err("inventory_limit".into());
            }
            file["path"] = json!(path);
            if valid_path(&path) {
                let (media_type, mime) = media_hint(&path);
                let result = evaluate(
                    &rules,
                    &routes,
                    &Sample {
                        path,
                        media_type,
                        pending: false,
                    },
                );
                if result["reason"] == "matched" && result["target_access"] == false {
                    // 以实际命中的规则为准，同一路径可被多条规则扫描。
                    let matched = doc
                        .users
                        .primary
                        .export_rules
                        .iter()
                        .find(|rule| result["id"] == rule.id)
                        .ok_or("missing_rule")?;
                    file["rule"] = result["id"].clone();
                    file["newVersion"] = json!(matches!(matched.on_change, Change::NewVersion));
                    file["skip"] = json!(matches!(matched.on_conflict, Conflict::Skip));
                    file["target"] = result["target"].clone();
                    file["mime"] = json!(mime);
                    candidates.push(file);
                    continue;
                }
            }
            if baseline {
                candidates.push(json!({"inode":file["inode"],"generation":file["generation"]}));
            }
        }
    }
    Ok(json!({"files":candidates}))
}

fn for_process(uid: u32, mut visit: impl FnMut(&Path) -> io::Result<()>) -> io::Result<()> {
    for entry in std::fs::read_dir("/proc")? {
        let entry = entry?;
        if !entry
            .file_name()
            .as_encoded_bytes()
            .iter()
            .all(u8::is_ascii_digit)
        {
            continue;
        }
        let mut check = || -> io::Result<()> {
            if entry.metadata()?.uid() != uid {
                return Ok(());
            }
            visit(&entry.path())
        };
        match check() {
            Ok(()) => {}
            Err(e) if e.kind() == io::ErrorKind::NotFound && !entry.path().exists() => {}
            Err(e) => return Err(e),
        }
    }
    Ok(())
}

// 同一 UID 的旧进程可能仍保留上次配置的放行或映射挂载。
fn check_mounts(doc: &Document, routes: &Routes, uid: u32) -> io::Result<()> {
    let expected = format!("/data/media/0/Android/data/{}/sdcard", doc.package_name);
    for_process(uid, |process| {
        let actual = std::fs::metadata(process.join("root/storage/emulated/0"))?;
        let isolated = std::fs::metadata(&expected)?;
        if (actual.dev(), actual.ino()) != (isolated.dev(), isolated.ino()) {
            return Err(io::Error::other("isolation_mount"));
        }
        let mounts = std::fs::read_to_string(process.join("mountinfo"))?;
        for line in mounts.lines() {
            let mount = line
                .split_ascii_whitespace()
                .nth(4)
                .ok_or_else(|| io::Error::other("mountinfo"))?;
            let Some(relative) = mount.strip_prefix("/storage/emulated/0/") else {
                continue;
            };
            let relative = relative
                .replace("\\040", " ")
                .replace("\\011", "\t")
                .replace("\\012", "\n")
                .replace("\\134", "\\");
            if routes.conflict(&relative).is_some() {
                continue;
            }
            if doc.users.primary.export_rules.iter().any(|rule| {
                rule.enabled
                    && (Path::new(&rule.source).starts_with(&relative)
                        || (rule.recursive && Path::new(&relative).starts_with(&rule.source)))
            }) {
                return Err(io::Error::other("source_mount"));
            }
        }
        Ok(())
    })
}

// 扫描后和发布许可前按进程视图复核同一文件，不跟随来源目录的符号链接。
pub fn writers(
    uid: u32,
    files: Vec<(u64, u64, String)>,
    provider: Option<u32>,
) -> io::Result<Vec<u64>> {
    let mut busy = Vec::new();
    let identities: std::collections::HashSet<_> =
        files.iter().map(|(dev, ino, _)| [*dev, *ino]).collect();
    for_process(uid, |root| {
        let view = File::open(root.join("root/storage/emulated/0"))?;
        for (dev, ino, path) in &files {
            if !valid_path(path) {
                return Err(io::Error::other("source_path"));
            }
            let mut file = view.try_clone()?;
            for part in path.split('/') {
                file = child(&file, part)?;
            }
            let current = file.metadata()?;
            if (current.dev(), current.ino()) != (*dev, *ino) {
                return Err(io::Error::other("source_view"));
            }
        }
        Ok(())
    })?;
    for owner in std::iter::once(uid).chain(provider) {
        for_process(owner, |root| {
            for fd in std::fs::read_dir(root.join("fd"))? {
                let fd = fd?;
                let meta = match std::fs::metadata(fd.path()) {
                    Ok(meta) => meta,
                    Err(e) if e.kind() == io::ErrorKind::NotFound => continue,
                    Err(e) => return Err(e),
                };
                if !identities.contains(&[meta.dev(), meta.ino()]) {
                    continue;
                }
                let info = std::fs::read_to_string(root.join("fdinfo").join(fd.file_name()))?;
                let flags = info
                    .lines()
                    .find_map(|line| line.strip_prefix("flags:"))
                    .and_then(|s| i32::from_str_radix(s.trim(), 8).ok())
                    .ok_or_else(|| io::Error::other("fd_flags"))?;
                if flags & libc::O_ACCMODE != libc::O_RDONLY {
                    busy.push(meta.ino());
                }
            }
            Ok(())
        })?;
    }
    Ok(busy)
}
