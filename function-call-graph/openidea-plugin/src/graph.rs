use openidea_runtime::{SnapshotData, SourceLocation};
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;

#[derive(Clone, Debug, Deserialize, Serialize)]
pub struct Node {
    pub id: String,
    pub label: String,
    pub location: Option<SourceLocation>,
    pub layer: i32,
    pub library: bool,
}

#[derive(Clone, Copy, Debug, Deserialize, Serialize, PartialEq, Eq)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum Kind {
    Call,
    Reference,
}

#[derive(Clone, Debug, Deserialize, Serialize)]
pub struct Site {
    pub kind: Kind,
    pub location: SourceLocation,
}

#[derive(Clone, Debug, Deserialize, Serialize)]
pub struct Edge {
    pub caller: String,
    pub callee: String,
    pub sites: Vec<Site>,
}

#[derive(Clone, Debug, Deserialize, Serialize)]
pub struct Diagnostic {
    pub location: Option<SourceLocation>,
    pub message: String,
}

#[derive(Clone, Debug, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Graph {
    pub root_id: String,
    pub depth: u8,
    pub nodes: Vec<Node>,
    pub edges: Vec<Edge>,
    pub truncated: bool,
    pub unresolved_calls: u32,
    pub diagnostics: Vec<Diagnostic>,
    #[serde(skip_serializing)]
    pub source_hashes: BTreeMap<String, String>,
}

impl SnapshotData for Graph {
    fn locations(&self) -> Vec<&SourceLocation> {
        self.nodes
            .iter()
            .filter_map(|node| node.location.as_ref())
            .chain(
                self.edges
                    .iter()
                    .flat_map(|edge| edge.sites.iter().map(|site| &site.location)),
            )
            .chain(
                self.diagnostics
                    .iter()
                    .filter_map(|diagnostic| diagnostic.location.as_ref()),
            )
            .collect()
    }

    fn source_hashes(&self) -> &BTreeMap<String, String> {
        &self.source_hashes
    }
}
