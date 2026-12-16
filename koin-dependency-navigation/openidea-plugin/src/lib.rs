mod index;

use index::{Index, Site};
use openidea_plugin::language_features::{Document, GutterAction, LanguageFeatures};
use openidea_plugin::views::{View, ViewEvent, Viewport, Views};
use openidea_plugin::{
    Context, Error, Event, Invocation, PickItem, Plugin, Position, host, register_plugin,
};
use openidea_runtime::{Analyzer, Runtime, fingerprint, setting, valid_path};
use serde::Deserialize;
use serde_json::{Value, json};

include!(concat!(env!("OUT_DIR"), "/bundled_analyzer.rs"));

const VIEW: &str = "koin";
const MAIN: &str = "dev.inmo.openidea.cli.MainKt";
const REFRESH: &str = "Save your files and Refresh Koin Dependencies before navigating.";

pub struct Koin;

impl Analyzer for Koin {
    type Data = Index;
    const VIEW: &'static str = VIEW;
    const TITLE: &'static str = "Koin Dependency Navigation";
    const MAIN_CLASS: &'static str = MAIN;
    const JAVA_VERSION: &'static str = "17";
    const SOURCE_LABEL: &'static str = "Kotlin and Java";
    const SOURCE_EXTENSIONS: &'static [&'static str] = &["kt", "java"];
    const TASK_TITLE: &'static str = "Indexing Koin dependencies";
    const PROJECT_MODEL: bool = true;

    fn bundle() -> Option<openidea_runtime::Bundle> {
        bundled_analyzer()
    }

    fn arguments(_ctx: &Invocation, root: &str, _options: &Value) -> Result<Vec<String>, Error> {
        let mut args = vec![
            "koin".into(),
            "--format".into(),
            "json".into(),
            "--source-hashes".into(),
        ];
        if setting("includeTests").unwrap_or(false) {
            args.push("--include-tests".into());
        }
        if let Some(model) = setting::<String>("modelPath").filter(|path| !path.is_empty()) {
            if !valid_path(&model) {
                return Err(Error::Invalid(
                    "The project analysis model must be a project-relative path.".into(),
                ));
            }
            args.extend(["--model".into(), model]);
        }
        args.extend(["--".into(), root.into()]);
        Ok(args)
    }
}

#[derive(Default)]
pub struct KoinDependencyNavigation {
    runtime: Runtime<Koin>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct NavigationRequest {
    root: String,
    site_id: String,
}

impl KoinDependencyNavigation {
    fn navigate(
        &mut self,
        ctx: &Invocation,
        argument: Option<&str>,
    ) -> Result<Option<String>, Error> {
        let project = ctx
            .project()
            .ok_or_else(|| Error::Invalid("Open a Kotlin project first.".into()))?;
        let root = project.root()?;
        let snapshot = self
            .runtime
            .snapshot(&root)
            .filter(|snapshot| !snapshot.stale);
        let Some(snapshot) = snapshot else {
            host::reveal_view(VIEW)?;
            return Err(Error::Failed(REFRESH.into()));
        };
        let origin = if let Some(argument) = argument {
            let request: NavigationRequest = serde_json::from_str(argument)
                .map_err(|_| Error::Invalid("Invalid Koin navigation request.".into()))?;
            if request.root != root {
                return Err(Error::Invalid(
                    "The Koin action belongs to another project.".into(),
                ));
            }
            snapshot
                .graph
                .site(&request.site_id)
                .cloned()
                .ok_or_else(|| Error::Failed(REFRESH.into()))?
        } else {
            let editor = ctx.editor().ok_or_else(|| {
                Error::Invalid("Place the caret on a Koin definition or lookup.".into())
            })?;
            let path = relative_path(&root, &editor.path()).ok_or_else(|| {
                Error::Invalid("The active editor is outside this project.".into())
            })?;
            let document = editor.document()?;
            if snapshot.graph.source_hashes.get(&path) != Some(&fingerprint(&document.text)) {
                self.runtime.invalidate(&root);
                host::reveal_view(VIEW)?;
                return Err(Error::Failed(REFRESH.into()));
            }
            let position = editor
                .selections()?
                .first()
                .map(|range| range.start)
                .unwrap_or_default();
            let candidates = caret_sites(&snapshot.graph, &path, position);
            match candidates.as_slice() {
                [] => return Err(Error::NotFound("No indexed Koin definition or lookup on this line. Open Koin Dependencies to inspect the index.".into())),
                [site] => (*site).clone(),
                _ => {
                    let Some(id) = pick_site("Choose Koin definition or lookup", &candidates)? else { return Ok(None) };
                    candidates.into_iter().find(|site| site.id == id).unwrap().clone()
                }
            }
        };
        let snapshot = self.runtime.snapshot(&root).unwrap();
        if project
            .read_file(&origin.location.path)
            .as_ref()
            .ok()
            .map(|text| fingerprint(text))
            != snapshot
                .graph
                .source_hashes
                .get(&origin.location.path)
                .cloned()
        {
            self.runtime.invalidate(&root);
            return Err(Error::Failed(REFRESH.into()));
        }
        let targets: Vec<&Site> = origin
            .targets
            .iter()
            .filter_map(|id| snapshot.graph.site(id))
            .collect();
        let target = match targets.as_slice() {
            [] => {
                return Err(Error::NotFound(format!(
                    "No matching {} in the indexed sources for {}.",
                    origin.kind.targets_label(),
                    origin.display_type
                )));
            }
            [site] => (*site).clone(),
            _ => {
                let Some(id) = pick_site(
                    &format!(
                        "Koin {} for {}",
                        origin.kind.targets_label(),
                        origin.display_type
                    ),
                    &targets,
                )?
                else {
                    return Ok(None);
                };
                targets
                    .into_iter()
                    .find(|site| site.id == id)
                    .unwrap()
                    .clone()
            }
        };
        // A picker can stay open while another window saves the origin file.
        if project
            .read_file(&origin.location.path)
            .as_ref()
            .ok()
            .map(|text| fingerprint(text))
            != self
                .runtime
                .snapshot(&root)
                .and_then(|snapshot| snapshot.graph.source_hashes.get(&origin.location.path))
                .cloned()
        {
            self.runtime.invalidate(&root);
            return Err(Error::Failed(REFRESH.into()));
        }
        self.runtime
            .open_source(&project, &root, &target.location)?;
        Ok(None)
    }
}

fn pick_site(title: &str, sites: &[&Site]) -> Result<Option<String>, Error> {
    let items: Vec<PickItem> = sites
        .iter()
        .map(|site| {
            PickItem::new(&site.id, &site.label).description(&format!(
                "{}:{}:{}",
                site.location.path, site.location.line, site.location.column
            ))
        })
        .collect();
    host::pick(title, &items)
}

fn caret_sites<'a>(index: &'a Index, path: &str, position: Position) -> Vec<&'a Site> {
    let line: Vec<&Site> = index
        .sites
        .iter()
        .filter(|site| site.location.path == path && site.location.line == position.line + 1)
        .collect();
    let exact: Vec<&Site> = line
        .iter()
        .copied()
        .filter(|site| {
            let start = site.location.column - 1;
            position.character >= start
                && position.character
                    <= start.saturating_add(site.operation.encode_utf16().count() as u32)
        })
        .collect();
    if exact.is_empty() { line } else { exact }
}

fn relative_path(root: &str, path: &str) -> Option<String> {
    fn normalized(path: &str) -> String {
        let path = path.replace('\\', "/");
        if let Some(path) = path.strip_prefix("//?/UNC/") {
            format!("//{path}")
        } else {
            path.strip_prefix("//?/").unwrap_or(&path).to_owned()
        }
    }
    let root = normalized(root);
    let root = root.trim_end_matches('/');
    let path = normalized(path);
    let prefix = path.get(..root.len())?;
    let windows = root.as_bytes().get(1) == Some(&b':') || root.starts_with("//");
    if !(prefix == root || windows && prefix.eq_ignore_ascii_case(root)) {
        return None;
    }
    let relative = path.get(root.len()..)?.strip_prefix('/')?;
    valid_path(relative).then(|| relative.to_owned())
}

impl Plugin for KoinDependencyNavigation {
    fn activate(&mut self, ctx: &Context) -> Result<(), Error> {
        self.runtime.activate(ctx)
    }
    fn run_command(
        &mut self,
        id: &str,
        ctx: &Invocation,
        argument: Option<&str>,
    ) -> Result<Option<String>, Error> {
        match id {
            "navigate" => self.navigate(ctx, argument),
            "refresh" => {
                host::reveal_view(VIEW)?;
                self.runtime.refresh(ctx, &json!({}))?;
                Ok(None)
            }
            _ => self.runtime.run_command(id, ctx, argument),
        }
    }
    fn handle_events(&mut self, events: &[Event], ctx: &Invocation) {
        self.runtime.handle_events(events, ctx);
    }
}

impl Views for KoinDependencyNavigation {
    fn render(
        &mut self,
        view: &str,
        viewport: Option<Viewport>,
        ctx: &Invocation,
    ) -> Result<View, Error> {
        self.runtime.render(view, viewport, ctx)
    }
    fn handle(&mut self, view: &str, event: ViewEvent, ctx: &Invocation) -> Result<(), Error> {
        self.runtime.handle(view, event, ctx)
    }
}

impl LanguageFeatures for KoinDependencyNavigation {
    fn gutter_actions(&mut self, doc: &Document) -> Vec<GutterAction> {
        // Providers have a 50 ms budget. Only the completed cache and current document are read.
        let Some(project) = host::project_of(&doc.path) else {
            return Vec::new();
        };
        let Ok(root) = project.root() else {
            return Vec::new();
        };
        let Some(path) = relative_path(&root, &doc.path) else {
            return Vec::new();
        };
        let Some(snapshot) = self
            .runtime
            .snapshot(&root)
            .filter(|snapshot| !snapshot.stale)
        else {
            return Vec::new();
        };
        if snapshot.graph.source_hashes.get(&path) != Some(&fingerprint(&doc.text)) {
            return Vec::new();
        }
        snapshot
            .graph
            .sites
            .iter()
            .filter(|site| site.location.path == path && !site.targets.is_empty())
            .map(|site| GutterAction {
                line: site.location.line - 1,
                icon: Some("navigate".into()),
                tooltip: format!(
                    "{}: {} matching {}",
                    site.display_type,
                    site.targets.len(),
                    site.kind.targets_label()
                ),
                command: "navigate".into(),
                argument: Some(json!({"root": root, "siteId": site.id}).to_string()),
            })
            .collect()
    }
}

register_plugin!(KoinDependencyNavigation, views, language_features);

#[cfg(test)]
mod tests;
