mod inventory;
mod legacy;
mod model;
#[path = "../../platform/paths.rs"]
pub mod paths;
mod preview;
mod platform {
    pub use crate::paths;
}
#[path = "../../config/real_paths.rs"]
mod real_paths;

use model::Document;
use preview::{Isolation, Sample};
use serde::Deserialize;
use serde_json::{Value, json};
use std::io::{self, Read};
use std::process::ExitCode;

#[derive(Deserialize)]
#[serde(deny_unknown_fields, rename_all = "snake_case")]
enum Request {
    Review {
        suggestions: Vec<legacy::Suggestion>,
    },
    Validate {
        document: Document,
    },
    Import {
        document: Document,
    },
    Writers {
        uid: u32,
        files: Vec<(u64, u64, String)>,
        provider: Option<u32>,
    },
    VersionedInventory {
        document: Document,
        isolation: Isolation,
        uid: u32,
        tracked: Option<std::collections::HashMap<u64, i64>>,
        provider: Option<u32>,
        #[serde(default)]
        publications: std::collections::HashMap<String, String>,
    },
    Preview {
        document: Document,
        isolation: Isolation,
        samples: Vec<Sample>,
    },
}

fn process(request: Request) -> Result<Value, String> {
    match request {
        Request::Review { suggestions } => Ok(
            json!({"authorized":false,"suggestions":suggestions.into_iter().map(legacy::Suggestion::review).collect::<Vec<_>>()}),
        ),
        Request::Validate { document } => {
            document.compile()?;
            Ok(json!({"authorized":false,"document":document}))
        }
        Request::Import { mut document } => {
            document.compile()?;
            let mut random = std::fs::File::open("/dev/urandom").map_err(|e| e.to_string())?;
            for rule in &mut document.users.primary.export_rules {
                rule.enabled = false;
                let mut bytes = [0u8; 16];
                random.read_exact(&mut bytes).map_err(|e| e.to_string())?;
                bytes[6] = bytes[6] & 0x0f | 0x40;
                bytes[8] = bytes[8] & 0x3f | 0x80;
                let hex = format!("{:032x}", u128::from_be_bytes(bytes));
                rule.id = format!(
                    "{}-{}-{}-{}-{}",
                    &hex[..8],
                    &hex[8..12],
                    &hex[12..16],
                    &hex[16..20],
                    &hex[20..]
                );
            }
            Ok(json!({"authorized":false,"document":document}))
        }
        Request::Writers {
            uid,
            files,
            provider,
        } => {
            let busy = inventory::writers(uid, files, provider).map_err(|e| e.to_string())?;
            Ok(json!({"busy":busy}))
        }
        Request::VersionedInventory {
            document,
            isolation,
            uid,
            tracked,
            provider,
            publications,
        } => inventory::inventory(document, isolation, uid, tracked, provider, publications),
        Request::Preview {
            document,
            isolation,
            samples,
        } => preview::preview(document, isolation, samples),
    }
}

fn run() -> Result<Value, String> {
    const LIMIT: u64 = 1024 * 1024;
    let mut data = Vec::new();
    io::stdin()
        .take(LIMIT + 1)
        .read_to_end(&mut data)
        .map_err(|e| e.to_string())?;
    if data.len() as u64 > LIMIT {
        return Err("request_too_large".into());
    }
    let request = serde_json::from_slice(&data).map_err(|e| e.to_string())?;
    process(request)
}

fn main() -> ExitCode {
    match run() {
        Ok(value) => {
            println!("{value}");
            ExitCode::SUCCESS
        }
        Err(error) => {
            eprintln!("{}", json!({"error":error}));
            ExitCode::FAILURE
        }
    }
}
