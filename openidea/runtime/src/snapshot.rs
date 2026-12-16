use openidea_plugin::Error;
use serde::{Deserialize, Serialize, de::DeserializeOwned};
use std::collections::BTreeMap;

/// Analyzer paths are relative to the project and use forward slashes.
pub fn valid_path(path: &str) -> bool {
    !path.is_empty()
        && !path.contains(['\\', '\0', ':'])
        && path.split('/').all(|part| !matches!(part, "" | "." | ".."))
}

#[derive(Clone, Debug, Deserialize, Serialize, PartialEq, Eq, PartialOrd, Ord)]
pub struct SourceLocation {
    pub path: String,
    pub offset: u32,
    pub line: u32,
    pub column: u32,
}

impl SourceLocation {
    pub fn is_valid(&self) -> bool {
        self.line > 0 && self.column > 0 && valid_path(&self.path)
    }
}

/// The graph sent to a webview and the consumed inputs needed to validate its locations.
/// Implementations should skip serializing their source hashes into browser messages.
pub trait SnapshotData: Serialize + DeserializeOwned {
    fn locations(&self) -> Vec<&SourceLocation>;
    fn source_hashes(&self) -> &BTreeMap<String, String>;

    fn parse(text: &str) -> Result<Self, Error> {
        let graph: Self = serde_json::from_str(text).map_err(|error| {
            Error::Failed(format!(
                "Invalid analyzer JSON: {error}. Use the CLI bundled with this OpenIDEA plugin."
            ))
        })?;
        if graph.locations().iter().any(|location| {
            !location.is_valid() || !graph.source_hashes().contains_key(&location.path)
        }) || graph.source_hashes().iter().any(|(path, hash)| {
            !valid_path(path)
                || hash.len() != 64
                || !hash
                    .bytes()
                    .all(|c| c.is_ascii_digit() || matches!(c, b'a'..=b'f'))
        }) {
            return Err(Error::Invalid(
                "The analyzer returned an invalid source location.".into(),
            ));
        }
        Ok(graph)
    }
}

pub struct Snapshot<D> {
    pub graph: D,
    pub stale: bool,
}
