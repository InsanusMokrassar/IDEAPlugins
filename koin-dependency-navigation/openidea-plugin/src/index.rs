use openidea_runtime::{SnapshotData, SourceLocation};
use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, BTreeSet};

#[derive(Clone, Copy, Debug, Deserialize, Serialize, PartialEq, Eq)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum Kind {
    Definition,
    Lookup,
}

impl Kind {
    pub fn targets_label(self) -> &'static str {
        match self {
            Self::Definition => "lookups",
            Self::Lookup => "definitions",
        }
    }
}

#[derive(Clone, Copy, Debug, Deserialize, Serialize, PartialEq, Eq)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum QualifierKind {
    None,
    Any,
    Named,
    Random,
    Dynamic,
}

#[derive(Clone, Debug, Deserialize, Serialize)]
pub struct Qualifier {
    pub kind: QualifierKind,
    pub value: Option<String>,
}

#[derive(Clone, Debug, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Site {
    pub id: String,
    pub kind: Kind,
    pub types: Vec<String>,
    pub display_type: String,
    pub qualifier: Qualifier,
    pub operation: String,
    pub label: String,
    pub location: SourceLocation,
    pub targets: Vec<String>,
}

#[derive(Clone, Debug, Deserialize, Serialize)]
pub struct Diagnostic {
    pub location: Option<SourceLocation>,
    pub message: String,
}

#[derive(Clone, Debug, Deserialize, Serialize)]
#[serde(try_from = "RawIndex")]
pub struct Index {
    pub sites: Vec<Site>,
    pub diagnostics: Vec<Diagnostic>,
    #[serde(rename = "sourceHashes", skip_serializing)]
    pub source_hashes: BTreeMap<String, String>,
}

#[derive(Deserialize)]
struct RawIndex {
    sites: Vec<Site>,
    diagnostics: Vec<Diagnostic>,
    #[serde(rename = "sourceHashes")]
    source_hashes: BTreeMap<String, String>,
}

impl TryFrom<RawIndex> for Index {
    type Error = String;

    fn try_from(raw: RawIndex) -> Result<Self, Self::Error> {
        let mut ids = BTreeMap::new();
        for site in &raw.sites {
            if site.id != format!("{}:{}", site.location.path, site.location.offset)
                || ids.insert(site.id.as_str(), site.kind).is_some()
                || site.types.is_empty()
                || site.operation.is_empty()
            {
                return Err("The Koin analyzer returned an invalid or duplicate site.".into());
            }
            let has_value = !matches!(
                site.qualifier.kind,
                QualifierKind::None | QualifierKind::Any
            );
            if has_value != site.qualifier.value.is_some() {
                return Err("The Koin analyzer returned an invalid qualifier.".into());
            }
        }
        for site in &raw.sites {
            let mut targets = BTreeSet::new();
            for target in &site.targets {
                if !targets.insert(target)
                    || !ids
                        .get(target.as_str())
                        .is_some_and(|kind| *kind != site.kind)
                {
                    return Err(
                        "The Koin analyzer returned an unknown or invalid navigation target."
                            .into(),
                    );
                }
            }
        }
        Ok(Self {
            sites: raw.sites,
            diagnostics: raw.diagnostics,
            source_hashes: raw.source_hashes,
        })
    }
}

impl Index {
    pub fn site(&self, id: &str) -> Option<&Site> {
        self.sites.iter().find(|site| site.id == id)
    }
}

impl SnapshotData for Index {
    fn locations(&self) -> Vec<&SourceLocation> {
        self.sites
            .iter()
            .map(|site| &site.location)
            .chain(
                self.diagnostics
                    .iter()
                    .filter_map(|item| item.location.as_ref()),
            )
            .collect()
    }

    fn source_hashes(&self) -> &BTreeMap<String, String> {
        &self.source_hashes
    }
}
