use super::MountPlanner;
use super::rules::{REAL_PATH_WILDCARD_EXPAND_LIMIT, has_path_wildcard, reduce_real_path_rules};
use crate::domain::PathMapping;
use crate::platform::{fs, module_paths, paths};
use crate::redirect::policy;

impl MountPlanner {
    pub fn apply_sdcard_redirect(
        &mut self,
        allowed_real_paths: &[String],
        excluded_real_paths: &[String],
        readonly_real_paths: &[String],
        path_mappings: &[PathMapping],
    ) -> bool {
        let resolved_target_storage =
            self.resolve_user_path(&self.normalize_path(&self.redirect_target));
        if resolved_target_storage.is_empty() {
            log::error!("redirect target empty");
            return false;
        }

        let resolved_target = self.to_data_media_backend_path(&resolved_target_storage);
        if resolved_target.is_empty() {
            log::error!(
                "redirect target not under storage/emulated: {}",
                resolved_target_storage
            );
            return false;
        }

        log::info!("redirect target={}", resolved_target_storage);
        log::debug!("redirect backend={}", resolved_target);
        log::info!(
            "mount args pkg={} uid={} user={} allow={} excl={} ro={} map={}",
            self.package_name,
            self.app_uid,
            self.user_id,
            allowed_real_paths.len(),
            excluded_real_paths.len(),
            readonly_real_paths.len(),
            path_mappings.len()
        );

        if !self.ensure_mount_namespace_prepared() {
            log::error!("mount ns init failed");
            return false;
        }

        let storage_path = format!("/storage/emulated/{}", self.user_id);
        let android_path = format!("{}/Android", storage_path);
        log::info!(
            "key mounts storage={} android={}",
            storage_path,
            android_path
        );

        // 将临时锚点置于 0700 的 /data/adb 模块私有目录下，避免在共享 /storage/ 暴露特征目录。
        let anchor_root = format!("{}/.anchors", module_paths::MODULE_DIR);
        let real_storage_anchor = format!("{}/u{}_p{}", anchor_root, self.user_id, unsafe {
            libc::getpid()
        });
        let mut is_real_storage_anchor_ready = false;
        if self.ensure_directory_exists(&anchor_root, false)
            && self.ensure_directory_exists(&real_storage_anchor, false)
        {
            for source_candidate in self.expand_storage_alias_paths(&storage_path) {
                if !fs::is_directory(&source_candidate) {
                    continue;
                }
                if self.bind_mount(&source_candidate, &real_storage_anchor, true) {
                    self.make_mount_private(&real_storage_anchor);
                    is_real_storage_anchor_ready = true;
                    log::info!(
                        "real storage anchored {} -> {}",
                        source_candidate,
                        real_storage_anchor
                    );
                    break;
                }
            }
        }
        if !is_real_storage_anchor_ready {
            let _ = fs::remove_directory(&real_storage_anchor);
            log::warn!(
                "real storage anchor failed, fallback to data/media: {}",
                real_storage_anchor
            );
        }

        let cleanup_anchor = |ready: bool| {
            if ready {
                self.detach_mount(&real_storage_anchor);
            }
            let _ = fs::remove_directory(&real_storage_anchor);
        };

        let data_media_root = format!("/data/media/{}", self.user_id);
        if !fs::is_directory(&data_media_root) {
            cleanup_anchor(is_real_storage_anchor_ready);
            log::error!("data/media missing: {}", data_media_root);
            return false;
        }

        if !self.ensure_directory_exists(&resolved_target, false) {
            cleanup_anchor(is_real_storage_anchor_ready);
            log::error!("mkdir redirect failed: {}", resolved_target);
            return false;
        }

        if !self.ensure_writable_mapped_directory(&resolved_target, self.app_uid) {
            log::warn!("fix redirect root perm failed: {}", resolved_target);
        }
        self.repair_redirect_target_directories(&resolved_target);

        let redirect_android_path = format!("{}/Android", resolved_target);
        if !self.ensure_directory_exists(&redirect_android_path, true) {
            cleanup_anchor(is_real_storage_anchor_ready);
            log::error!("mkdir android placeholder failed");
            return false;
        }

        let mut is_storage_redirect_applied = false;
        if !self.bind_mount_with_storage_aliases(
            &resolved_target,
            &storage_path,
            true,
            super::PrimaryMountFailure::AbortAll,
            Some("storage main mount failed"),
            Some("storage alias mount failed"),
            Some("storage alias mount ok"),
            Some(&mut is_storage_redirect_applied),
        ) {
            cleanup_anchor(is_real_storage_anchor_ready);
            log::error!("storage redirect failed");
            return false;
        }

        if !is_storage_redirect_applied {
            cleanup_anchor(is_real_storage_anchor_ready);
            log::error!("storage redirect failed (no mount point)");
            return false;
        }

        let mut restored_real_paths: Vec<String> = Vec::new();
        if !self.restore_scoped_android_directories(
            &android_path,
            &data_media_root,
            &mut restored_real_paths,
        ) {
            cleanup_anchor(is_real_storage_anchor_ready);
            log::error!("scoped android restore failed");
            return false;
        }
        if !allowed_real_paths.is_empty() {
            let real_base_path = if is_real_storage_anchor_ready {
                real_storage_anchor.as_str()
            } else {
                data_media_root.as_str()
            };

            let mut resolved_paths: Vec<String> = Vec::with_capacity(allowed_real_paths.len());
            for path in allowed_real_paths {
                let resolved =
                    self.resolve_user_path(&self.resolve_placeholders(&self.normalize_path(path)));
                if resolved.is_empty() {
                    continue;
                }
                if paths::has_unsafe_segments(&resolved) {
                    continue;
                }
                if resolved == storage_path {
                    log::warn!("skip allow (whole storage not supported): {}", resolved);
                    continue;
                }
                if !paths::starts_with(&resolved, &format!("{}/", storage_path)) {
                    log::warn!("skip allow (not under storage): {}", resolved);
                    continue;
                }
                resolved_paths.push(resolved);
            }

            resolved_paths.sort();
            resolved_paths.dedup();

            let effective_rules = reduce_real_path_rules(resolved_paths);
            let mut effective_paths: Vec<String> = Vec::with_capacity(effective_rules.len());
            for rule in effective_rules {
                if has_path_wildcard(&rule) {
                    let expanded =
                        Self::expand_real_path_wildcard(&rule, &storage_path, real_base_path);
                    if expanded.is_empty() {
                        log::warn!("allow wildcard no match: {}", rule);
                    } else if expanded.len() >= REAL_PATH_WILDCARD_EXPAND_LIMIT {
                        log::warn!(
                            "allow wildcard limit path={} limit={}",
                            rule,
                            REAL_PATH_WILDCARD_EXPAND_LIMIT
                        );
                    }
                    effective_paths.extend(expanded);
                } else {
                    effective_paths.push(rule);
                }
            }
            effective_paths.sort();
            effective_paths.dedup();

            for allowed_path in effective_paths {
                let mut relative = allowed_path[storage_path.len()..].to_string();
                if relative.starts_with('/') {
                    relative.remove(0);
                }
                if relative.is_empty() {
                    continue;
                }

                let real_source = format!("{}/{}", real_base_path, relative);
                if is_real_storage_anchor_ready {
                    if !fs::is_directory(&real_source) {
                        log::warn!("real path missing, skip: {}", real_source);
                        continue;
                    }
                } else if !self.ensure_writable_mapped_directory(&real_source, self.app_uid) {
                    log::warn!("real path missing and mkdir failed: {}", real_source);
                    continue;
                }

                if !self.ensure_directory_exists(&allowed_path, true) {
                    log::warn!("mkdir allow failed: {}", allowed_path);
                    continue;
                }

                let mut is_restored_allowed_path = false;
                let _ = self.bind_mount_with_storage_aliases(
                    &real_source,
                    &allowed_path,
                    true,
                    super::PrimaryMountFailure::StopCurrentTarget,
                    None,
                    Some("allow alias restore failed"),
                    Some("allow alias restore ok"),
                    Some(&mut is_restored_allowed_path),
                );
                if is_restored_allowed_path {
                    log::info!("allow restored {}", allowed_path);
                    restored_real_paths.push(allowed_path);
                }
            }
        }

        // 排除覆盖恢复的真实目录，显式映射随后覆盖排除，保持与路径路由一致。
        if !self.apply_excluded_real_paths(
            excluded_real_paths,
            &restored_real_paths,
            &storage_path,
            &resolved_target,
        ) {
            cleanup_anchor(is_real_storage_anchor_ready);
            return false;
        }

        if !path_mappings.is_empty() {
            let resolved_mappings = self.resolve_path_mappings(path_mappings, &storage_path);
            log::info!(
                "map resolve in={} effective={}",
                path_mappings.len(),
                resolved_mappings.len()
            );
            // 公共目录沿用系统存储视图，避免多个应用轮流接管同一底层目录。
            let source_root = if is_real_storage_anchor_ready {
                &real_storage_anchor
            } else {
                &data_media_root
            };
            self.apply_resolved_path_mappings(
                &resolved_mappings,
                &storage_path,
                source_root,
                true,
                is_real_storage_anchor_ready,
            );
        }
        cleanup_anchor(is_real_storage_anchor_ready);

        if !self.apply_readonly_real_paths(readonly_real_paths, &storage_path) {
            return false;
        }

        log::info!("redirect done");
        true
    }

    // 仅恢复当前包与同共享 UID 成员包的 Android/{data,obb,media} 子树，防止跨包目录泄露。
    fn restore_scoped_android_directories(
        &self,
        android_path: &str,
        data_media_root: &str,
        restored_real_paths: &mut Vec<String>,
    ) -> bool {
        if self.package_name.is_empty() || paths::has_unsafe_segments(&self.package_name) {
            log::error!("invalid package name for scoped android restore");
            return false;
        }

        let scoped_packages = self.collect_scoped_android_packages();
        let categories = ["data", "obb", "media"];
        let mut is_ok = true;

        for category in categories {
            let source_root = format!("{}/Android/{}", data_media_root, category);
            let target_root = format!("{}/{}", android_path, category);
            if !self.ensure_directory_exists(&target_root, true) {
                log::error!("scoped android category mkdir failed: {}", target_root);
                is_ok = false;
                continue;
            }

            for pkg in &scoped_packages {
                let source = format!("{}/{}", source_root, pkg);
                let target = format!("{}/{}", target_root, pkg);
                if !fs::is_directory(&source) {
                    continue;
                }
                if !self.ensure_directory_exists(&target, true) {
                    log::error!("scoped android target mkdir failed: {}", target);
                    if pkg == &self.package_name && category == "data" {
                        is_ok = false;
                    }
                    continue;
                }

                let mut is_mounted = false;
                let bind_ok = self.bind_mount_with_storage_aliases(
                    &source,
                    &target,
                    true,
                    super::PrimaryMountFailure::StopCurrentTarget,
                    None,
                    Some("scoped android alias restore failed"),
                    Some("scoped android alias restore ok"),
                    Some(&mut is_mounted),
                );
                if !bind_ok || !is_mounted {
                    log::error!(
                        "scoped android restore failed pkg={} category={} src={} dst={}",
                        pkg,
                        category,
                        source,
                        target
                    );
                    if pkg == &self.package_name && category == "data" {
                        is_ok = false;
                    }
                    continue;
                }

                restored_real_paths.push(target);
                log::info!("scoped android restored pkg={} category={}", pkg, category);
            }
        }
        is_ok
    }

    fn collect_scoped_android_packages(&self) -> Vec<String> {
        policy::refresh_shared_uid_cache();
        let mut packages = vec![self.package_name.clone()];
        for member in policy::get_shared_group_members(&self.package_name) {
            if !member.is_empty()
                && !paths::has_unsafe_segments(&member)
                && !packages.iter().any(|item| item == &member)
            {
                packages.push(member);
            }
        }
        packages
    }

    pub fn apply_path_mappings_only(&mut self, path_mappings: &[PathMapping]) -> bool {
        if !self.ensure_mount_namespace_prepared() {
            log::error!("mount ns init failed");
            return false;
        }

        if path_mappings.is_empty() {
            log::info!("map-only: no mappings, skip");
            return true;
        }

        let storage_path = format!("/storage/emulated/{}", self.user_id);
        let data_media_root = format!("/data/media/{}", self.user_id);
        if !fs::is_directory(&data_media_root) {
            log::error!("data/media missing: {}", data_media_root);
            return false;
        }

        let resolved_mappings = self.resolve_path_mappings(path_mappings, &storage_path);
        log::info!(
            "map-only resolve in={} effective={}",
            path_mappings.len(),
            resolved_mappings.len()
        );

        let is_any_applied = self.apply_resolved_path_mappings(
            &resolved_mappings,
            &storage_path,
            &data_media_root,
            false,
            false,
        );

        if !is_any_applied {
            log::warn!("map-only: nothing applied");
        } else {
            log::info!("map-only done");
        }

        true
    }
}
