use regex::{Regex, RegexBuilder};
use serde::{Deserialize, Deserializer, Serialize};
use std::collections::HashSet;

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
pub struct Document {
    pub schema_version: u32,
    pub package_name: String,
    pub users: Users,
}

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
pub struct Users {
    #[serde(rename = "0")]
    pub primary: Profile,
}

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
pub struct Profile {
    pub volume: String,
    pub export_rules: Vec<Rule>,
}

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
pub struct Rule {
    pub id: String,
    pub title: String,
    pub enabled: bool,
    pub source: String,
    pub target: String,
    pub recursive: bool,
    pub layout: Layout,
    pub skip_temp: bool,
    #[serde(rename = "match", deserialize_with = "required_filter")]
    pub filter: Option<Filter>,
    #[serde(default)]
    pub exclude_suffixes: Vec<String>,
    #[serde(default)]
    pub exclude_contains: Vec<String>,
    pub on_conflict: Conflict,
    pub on_change: Change,
}

// 必须明确填写 null 才表示全选，遗漏字段不扩大范围。
fn required_filter<'de, D: Deserializer<'de>>(d: D) -> Result<Option<Filter>, D::Error> {
    Option::deserialize(d)
}

#[derive(Deserialize, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum Layout {
    Preserve,
    Flat,
}
#[derive(Deserialize, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum Conflict {
    KeepBoth,
    Skip,
}
#[derive(Deserialize, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum Change {
    KeepFirst,
    NewVersion,
}

#[derive(Deserialize, Serialize)]
#[serde(tag = "field", rename_all = "snake_case", deny_unknown_fields)]
pub enum Filter {
    LegacyFilename { pattern: String },
    Filename { pattern: String, ignore_case: bool },
    RelativePath { pattern: String, ignore_case: bool },
    Extensions { values: Vec<String> },
    MediaType { values: Vec<MediaType> },
}

#[derive(Deserialize, Serialize, PartialEq, Copy, Clone)]
#[serde(rename_all = "snake_case")]
pub enum MediaType {
    Image,
    Video,
    Audio,
    Other,
}

pub struct Compiled<'a> {
    pub rule: &'a Rule,
    regex: Option<Regex>,
}

pub fn valid_path(path: &str) -> bool {
    path.len() <= 4000
        && !path
            .split('/')
            .next()
            .is_some_and(|v| v.eq_ignore_ascii_case("Android"))
        && path.split('/').all(|v| {
            !v.is_empty()
                && v.len() <= 255
                && !v.starts_with('.')
                && !v.ends_with('.')
                && v.trim() == v
                && !v.contains(['\\', '*', '?', ':', '"', '<', '>', '|'])
                && !v.contains(char::is_control)
        })
}

pub fn valid_target(path: &str) -> bool {
    valid_path(path)
        && matches!(
            path.split_once('/'),
            Some((
                "Download" | "Documents" | "Movies" | "Pictures" | "Music" | "DCIM",
                _
            ))
        )
}

fn valid_id(s: &str) -> bool {
    s.len() == 36
        && s.bytes().enumerate().all(|(i, b)| {
            if matches!(i, 8 | 13 | 18 | 23) {
                b == b'-'
            } else {
                b.is_ascii_hexdigit()
            }
        })
}

impl Document {
    pub fn compile(&self) -> Result<Vec<Compiled<'_>>, String> {
        let profile = &self.users.primary;
        if self.schema_version != 1
            || profile.volume != "external_primary"
            || profile.export_rules.len() > 64
        {
            return Err("unsupported_scope".into());
        }
        if self.package_name.len() > 255
            || self.package_name.split('.').any(|s| {
                !s.starts_with(|c: char| c.is_ascii_alphabetic())
                    || !s.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_')
            })
        {
            return Err("invalid_package".into());
        }
        let mut ids = HashSet::new();
        let mut closed = HashSet::new();
        let mut rules = Vec::new();
        for rule in &profile.export_rules {
            if !valid_id(&rule.id) || !ids.insert(rule.id.to_ascii_lowercase()) {
                return Err("invalid_or_duplicate_id".into());
            }
            if rule.enabled && closed.contains(&rule.source) {
                return Err(format!("{}: shadowed", rule.id));
            }
            if rule.enabled
                && rule.filter.is_none()
                && rule.exclude_suffixes.is_empty()
                && rule.exclude_contains.is_empty()
            {
                closed.insert(&rule.source);
            }
            rules.push(rule.compile().map_err(|e| format!("{}: {e}", rule.id))?);
        }
        Ok(rules)
    }
}

impl Rule {
    pub fn compile(&self) -> Result<Compiled<'_>, String> {
        if !valid_path(&self.source) || !valid_target(&self.target) {
            return Err("invalid_path".into());
        }
        if self
            .exclude_suffixes
            .iter()
            .chain(&self.exclude_contains)
            .any(|v| v.is_empty() || v.contains('/') || v.contains(char::is_control))
        {
            return Err("invalid_exclusion".into());
        }
        let regex = match &self.filter {
            Some(
                filter @ (Filter::Filename { pattern, .. }
                | Filter::RelativePath { pattern, .. }
                | Filter::LegacyFilename { pattern }),
            ) => {
                let ignore_case = matches!(
                    filter,
                    Filter::Filename {
                        ignore_case: true,
                        ..
                    } | Filter::RelativePath {
                        ignore_case: true,
                        ..
                    }
                );
                if pattern.trim().is_empty() || pattern.len() > 2048 {
                    return Err("invalid_pattern".into());
                }
                Some(
                    RegexBuilder::new(pattern)
                        .case_insensitive(ignore_case)
                        .size_limit(1 << 20)
                        .dfa_size_limit(1 << 20)
                        .build()
                        .map_err(|e| e.to_string())?,
                )
            }
            Some(Filter::Extensions { values })
                if values.is_empty()
                    || values.iter().any(|v| {
                        v.is_empty()
                            || v.contains(['.', '/', '\\', '*', '?'])
                            || v.contains(char::is_whitespace)
                    }) =>
            {
                return Err("invalid_extensions".into());
            }
            Some(Filter::MediaType { values }) if values.is_empty() => {
                return Err("empty_types".into());
            }
            _ => None,
        };
        Ok(Compiled { rule: self, regex })
    }
}

impl Compiled<'_> {
    pub fn rejection(&self, relative: &str, name: &str, media: MediaType) -> Option<&'static str> {
        let rule = self.rule;
        if !rule.recursive && relative.contains('/') {
            return Some("nested");
        }
        let lower = name.to_lowercase();
        if rule.skip_temp
            && [
                ".tmp",
                ".temp",
                ".part",
                ".partial",
                ".crdownload",
                ".download",
                ".downloading",
            ]
            .iter()
            .any(|s| lower.ends_with(s))
        {
            return Some("temporary");
        }
        if rule
            .exclude_suffixes
            .iter()
            .any(|s| lower.ends_with(&s.to_lowercase()))
            || rule
                .exclude_contains
                .iter()
                .any(|s| lower.contains(&s.to_lowercase()))
        {
            return Some("excluded");
        }
        let matched = match &rule.filter {
            None => true,
            Some(Filter::Extensions { values }) => name
                .rsplit_once('.')
                .is_some_and(|(_, ext)| values.iter().any(|v| ext.eq_ignore_ascii_case(v))),
            Some(Filter::MediaType { values }) => values.contains(&media),
            Some(Filter::LegacyFilename { .. }) => {
                self.regex.as_ref().is_some_and(|r| r.is_match(&lower))
            }
            Some(Filter::Filename { .. }) => self.regex.as_ref().is_some_and(|r| r.is_match(name)),
            Some(Filter::RelativePath { .. }) => {
                self.regex.as_ref().is_some_and(|r| r.is_match(relative))
            }
        };
        (!matched).then_some("unmatched")
    }
}
