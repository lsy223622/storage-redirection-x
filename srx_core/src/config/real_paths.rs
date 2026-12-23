use crate::platform::paths;

#[derive(Clone, Copy, PartialEq, Eq)]
pub(crate) enum RealPathRuleKind {
    Allowed,
    Excluded,
    ReadOnly,
}

// ! 前缀表示排除规则，^ 前缀表示只读规则，返回 (规则类型, 绝对路径)
pub(crate) fn resolve_allowed_path_rule_for_user(
    raw_path: &str,
    storage_root: &str,
) -> Option<(RealPathRuleKind, String)> {
    let raw_trimmed = raw_path.trim();
    if raw_trimmed.is_empty() {
        return None;
    }

    let (rule_kind, path_body) = if let Some(stripped) = raw_trimmed.strip_prefix('!') {
        (RealPathRuleKind::Excluded, stripped.trim_start())
    } else if let Some(stripped) = raw_trimmed.strip_prefix('^') {
        (RealPathRuleKind::ReadOnly, stripped.trim_start())
    } else {
        (RealPathRuleKind::Allowed, raw_trimmed)
    };

    let mut normalized = paths::normalize(path_body);
    if normalized.is_empty() {
        return None;
    }
    if rule_kind == RealPathRuleKind::Excluded {
        normalized = normalize_excluded_hidden_segments(&normalized);
    }
    if paths::has_unsafe_segments(&normalized) {
        return None;
    }
    if normalized.starts_with('/') {
        return None;
    }

    normalized = format!("{}/{}", storage_root, normalized);
    normalized = paths::normalize(&normalized);
    if normalized == storage_root {
        return None;
    }
    if !paths::starts_with(&normalized, &format!("{}/", storage_root)) {
        return None;
    }

    Some((rule_kind, normalized))
}

fn normalize_excluded_hidden_segments(path: &str) -> String {
    if !path.contains("!.") {
        return path.to_string();
    }

    path.split('/')
        .map(normalize_excluded_hidden_segment)
        .collect::<Vec<_>>()
        .join("/")
}

fn normalize_excluded_hidden_segment(segment: &str) -> &str {
    if !segment.starts_with("!.") || segment.len() <= 2 {
        return segment;
    }

    let normalized = &segment[1..];
    if normalized == "." || normalized == ".." {
        return segment;
    }
    normalized
}

// 映射路径拒绝 ! 与 ^ 前缀，只接受普通相对路径
pub(crate) fn resolve_allowed_path_for_user(raw_path: &str, storage_root: &str) -> String {
    match resolve_allowed_path_rule_for_user(raw_path, storage_root) {
        Some((RealPathRuleKind::Allowed, resolved)) => resolved,
        _ => String::new(),
    }
}
