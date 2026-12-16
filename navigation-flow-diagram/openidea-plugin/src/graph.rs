use openidea_runtime::{SnapshotData, SourceLocation};
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;

#[derive(Clone, Debug, Deserialize, Serialize)]
pub struct Configuration {
    pub name: String,
    pub declaration: SourceLocation,
}

#[derive(Clone, Debug, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ViewBinding {
    pub view_name: String,
    pub config_name: String,
    pub declaration: SourceLocation,
    pub registration: Option<SourceLocation>,
}

#[derive(Clone, Debug, Deserialize, Serialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum TransitionKind {
    Navigation,
    Containment,
    Back,
}

#[derive(Clone, Debug, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Transition {
    pub source_config: Option<String>,
    pub target_config: Option<String>,
    pub operation: String,
    pub kind: TransitionKind,
    pub location: SourceLocation,
}

#[derive(Clone, Debug, Deserialize, Serialize)]
pub struct Diagnostic {
    pub location: Option<SourceLocation>,
    pub message: String,
}

#[derive(Clone, Debug, Deserialize, Serialize)]
pub struct Graph {
    pub configurations: Vec<Configuration>,
    pub views: Vec<ViewBinding>,
    pub transitions: Vec<Transition>,
    pub diagnostics: Vec<Diagnostic>,
    // The browser only needs the graph; consumed-input hashes stay in the adapter.
    #[serde(rename = "sourceHashes", skip_serializing)]
    pub source_hashes: BTreeMap<String, String>,
}

impl SnapshotData for Graph {
    fn locations(&self) -> Vec<&SourceLocation> {
        self.configurations
            .iter()
            .map(|configuration| &configuration.declaration)
            .chain(self.views.iter().flat_map(|view| {
                std::iter::once(&view.declaration).chain(view.registration.iter())
            }))
            .chain(
                self.transitions
                    .iter()
                    .map(|transition| &transition.location),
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
