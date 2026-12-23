use crate::model::{Change, Conflict, Document, Filter, MediaType, valid_path};
use crate::preview::{Isolation, Routes, Sample, evaluate};
use serde_json::{Value, json};
use std::fs::{File, OpenOptions};
use std::io;
use std::os::fd::AsRawFd;
use std::os::unix::fs::{MetadataExt, OpenOptionsExt};

fn child(dir: &File, name: &str) -> io::Result<File> {
    OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_PATH | libc::O_NOFOLLOW)
        .open(format!("/proc/self/fd/{}/{name}", dir.as_raw_fd()))
}

fn scan(root: &str, recursive: bool, uid: u32) -> io::Result<Vec<Value>> {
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
            let name = entry?
                .file_name()
                .into_string()
                .map_err(|_| io::Error::other("encoding"))?;
            let file = child(&parent, &name)?;
            let m = file.metadata()?;
            if m.dev() != device {
                continue;
            }
            let path = format!("{prefix}{name}");
            if m.is_dir() && recursive {
                stack.push((file, format!("{path}/")));
            } else if m.is_file() && m.nlink() == 1 && m.uid() == uid && m.size() > 0 {
                files.push(json!({
                    "path":path, "inode":m.ino(), "modified":m.mtime()*1000+m.mtime_nsec()/1_000_000,
                    "version":format!("{}:{}:{}:{}:{}:{}:{}",m.dev(),m.ino(),m.size(),m.mtime(),m.mtime_nsec(),m.ctime(),m.ctime_nsec())
                }));
            }
        }
    }
    Ok(files)
}

pub fn inventory(doc: Document, config: Isolation, uid: u32) -> Result<Value, String> {
    if unsafe { libc::geteuid() } != 0 || !config.enabled || config.package_name != doc.package_name
    {
        return Err("isolation_required".into());
    }
    let rules = doc.compile()?;
    let routes = Routes::new(config)?;
    let mut seen = std::collections::HashSet::new();
    let mut candidates = Vec::new();
    for rule in doc
        .users
        .primary
        .export_rules
        .iter()
        .filter(|rule| rule.enabled)
    {
        if !matches!(
            rule.target.split('/').next(),
            Some("Download" | "Documents")
        ) || !matches!(rule.on_change, Change::KeepFirst)
            || !matches!(rule.on_conflict, Conflict::KeepBoth)
            || matches!(rule.filter, Some(Filter::MediaType { .. }))
            || routes.conflict(&rule.source).is_some()
        {
            return Err("unsupported_delivery".into());
        }
        let root = format!(
            "data/media/0/Android/data/{}/sdcard/{}",
            doc.package_name, rule.source
        );
        for mut file in scan(&root, rule.recursive, uid).map_err(|e| e.to_string())? {
            let path = format!("{}/{}", rule.source, file["path"].as_str().ok_or("path")?);
            if !seen.insert(path.clone()) {
                continue;
            }
            if seen.len() > 4096 {
                return Err("inventory_limit".into());
            }
            file["path"] = json!(path);
            if valid_path(&path) {
                let result = evaluate(
                    &rules,
                    &routes,
                    &Sample {
                        path,
                        media_type: MediaType::Other,
                        pending: false,
                    },
                );
                if result["reason"] == "matched" && result["target_access"] == false {
                    file["target"] = result["target"].clone();
                }
            }
            candidates.push(file);
        }
    }
    Ok(json!({"files":candidates}))
}
