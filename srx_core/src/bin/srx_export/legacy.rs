use crate::model::{Filter, valid_path, valid_target};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
pub struct Suggestion {
    source: String,
    target: String,
    title: Option<Title>,
    summary: Option<String>,
    mask: Option<String>,
    allow_child: Option<bool>,
    allow_temp: Option<bool>,
    call_media_scan: Option<bool>,
    add_to_downloads: Option<bool>,
}

#[derive(Deserialize, Serialize)]
#[serde(untagged)]
enum Title {
    Text(String),
    Localized(std::collections::BTreeMap<String, String>),
}

// 仅转换已对照的旧表达式。未知 Java 语义留给用户复核。
fn translate(mask: &str) -> Option<(&str, &str, &str)> {
    match mask {
        r"^(?!.*?\.temp\.).*\.mp4$" => Some((r"^.*\.mp4$", "", ".temp.")),
        r".+(?<!\.downloading)$" => Some((".+$", ".downloading", "")),
        r".*(?<!\.tmp)$" => Some((".*$", ".tmp", "")),
        r".+\.(jpg|bmp|gif|png|webp|jpeg)$"
        | r".+\.(jpg|png|gif)$"
        | r".+\.(eudb)$"
        | r".+\.mp4$"
        | r".+\.(jpg|png|webp)$" => Some((mask, "", "")),
        _ => None,
    }
}

impl Suggestion {
    pub fn review(self) -> Value {
        let mut review = Vec::new();
        if !valid_path(&self.source) || !valid_target(&self.target) {
            review.push("invalid_path");
        }
        if self.allow_child.is_none() {
            review.push("recursive");
        }
        if self.allow_temp != Some(false) {
            review.push("temporary");
        }
        let mut suffixes = Vec::new();
        let mut contains = Vec::new();
        let filter = match self.mask.as_deref() {
            None | Some("") => {
                review.push("confirm_all");
                None
            }
            Some(mask) => match translate(mask) {
                Some((pattern, suffix, part)) => {
                    if !suffix.is_empty() {
                        suffixes.push(suffix);
                    }
                    if !part.is_empty() {
                        contains.push(part);
                    }
                    Some(Filter::LegacyFilename {
                        pattern: pattern.into(),
                    })
                }
                None => {
                    review.push("unsupported_mask");
                    None
                }
            },
        };
        json!({"original":self,"enabled":false,"review":review,"recursive":self.allow_child,
 "skip_temp":self.allow_temp.map(|v|!v),"suggested_filter":filter,"exclude_suffixes":suffixes,"exclude_contains":contains})
    }
}
