use crate::model::{Compiled, Document, Layout, MediaType, valid_path};
use crate::platform::paths;
use crate::real_paths::{
    RealPathRuleKind, resolve_allowed_path_for_user, resolve_allowed_path_rule_for_user,
};
use serde::Deserialize;
use serde_json::{Value, json};
use std::collections::HashSet;

const ROOT: &str = "/storage/emulated/0";

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Isolation {
    pub(super) package_name: String,
    pub(super) enabled: bool,
    allowed_real_paths: Vec<String>,
    path_mappings: Vec<[String; 2]>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Sample {
    pub(super) path: String,
    pub(super) media_type: MediaType,
    pub(super) pending: bool,
}

pub(super) struct Routes {
    real: Vec<(RealPathRuleKind, String)>,
    mappings: Vec<(String, String)>,
}

impl Routes {
    pub(super) fn new(config: Isolation) -> Result<Self, String> {
        let real = config
            .allowed_real_paths
            .iter()
            .map(|raw| resolve_allowed_path_rule_for_user(raw, ROOT).ok_or("invalid_real_path"))
            .collect::<Result<_, _>>()?;
        let mut mappings = Vec::new();
        let mut seen = HashSet::new();
        for [from, to] in config.path_mappings {
            let from = resolve_allowed_path_for_user(&from, ROOT);
            let to = resolve_allowed_path_for_user(&to, ROOT);
            if from.is_empty() || to.is_empty() || !seen.insert(from.clone()) {
                return Err("invalid_mapping".into());
            }
            if from != to {
                mappings.push((from, to));
            }
        }
        Ok(Self { real, mappings })
    }

    pub(super) fn conflict(&self, path: &str) -> Option<&'static str> {
        let full = format!("{ROOT}/{path}");
        if self.mappings.iter().any(|(from, _)| {
            full == *from || full.strip_prefix(from).is_some_and(|s| s.starts_with('/'))
        }) {
            return Some("mapped");
        }
        let mut reason = None;
        for (kind, pattern) in &self.real {
            if !paths::matches(pattern, &full, true) {
                continue;
            }
            match kind {
                RealPathRuleKind::Excluded => return None,
                RealPathRuleKind::ReadOnly => reason = Some("readonly"),
                RealPathRuleKind::Allowed => {
                    reason.get_or_insert("allowed");
                }
            }
        }
        reason
    }

    fn target_access(&self, path: &str) -> bool {
        let full = format!("{ROOT}/{path}");
        self.mappings
            .iter()
            .any(|(_, to)| paths::matches(to, &full, true))
            || matches!(self.conflict(path), Some("allowed" | "readonly"))
    }
}

fn collection(target: &str, media: MediaType) -> Option<&'static str> {
    match (target.split('/').next()?, media) {
        ("Download", _) => Some("downloads"),
        ("Documents", _) => Some("file"),
        ("DCIM" | "Pictures", MediaType::Image) => Some("images/media"),
        ("DCIM" | "Pictures" | "Movies", MediaType::Video) => Some("video/media"),
        ("Music", MediaType::Audio) => Some("audio/media"),
        _ => None,
    }
}

pub(super) fn evaluate(rules: &[Compiled<'_>], routes: &Routes, s: &Sample) -> Value {
    if !valid_path(&s.path) {
        return json!({"reason":"unsafe_path"});
    }
    if s.pending {
        return json!({"reason":"pending"});
    }
    if let Some(reason) = routes.conflict(&s.path) {
        return json!({"reason":reason});
    }
    let Some((_, name)) = s.path.rsplit_once('/') else {
        return json!({"reason":"outside"});
    };
    let group = rules
        .iter()
        .filter(|r| {
            r.rule.enabled
                && s.path
                    .strip_prefix(&r.rule.source)
                    .is_some_and(|rest| rest.starts_with('/'))
        })
        .map(|r| &r.rule.source)
        .max_by_key(|v| v.len());
    let Some(source) = group else {
        return json!({"reason":"outside"});
    };
    let relative = &s.path[source.len() + 1..];
    let mut skipped = Vec::new();
    for candidate in rules
        .iter()
        .filter(|r| r.rule.enabled && &r.rule.source == source)
    {
        let rule = candidate.rule;
        if let Some(reason) = candidate.rejection(relative, name, s.media_type) {
            skipped.push(json!({"id":rule.id,"reason":reason}));
            continue;
        }
        let suffix = match rule.layout {
            Layout::Preserve => relative,
            Layout::Flat => name,
        };
        let target = format!("{}/{suffix}", rule.target);
        if !valid_path(&target) {
            return json!({"id":rule.id,"reason":"invalid_target"});
        }
        let Some(table) = collection(&target, s.media_type) else {
            return json!({"id":rule.id,"reason":"incompatible"});
        };
        return json!({"id":rule.id,"target":target,"collection":table,"target_access":routes.target_access(&target),"reason":"matched"});
    }
    json!({"reason":"filtered","skipped":skipped})
}

pub fn preview(doc: Document, config: Isolation, samples: Vec<Sample>) -> Result<Value, String> {
    if samples.len() > 512 {
        return Err("too_many_samples".into());
    }
    let rules = doc.compile()?;
    if !config.enabled || doc.package_name != config.package_name {
        return Err("isolation_required".into());
    }
    let routes = Routes::new(config)?;
    let results: Vec<_> = samples
        .iter()
        .map(|s| evaluate(&rules, &routes, s))
        .collect();
    Ok(json!({"authorized":false,"results":results}))
}
