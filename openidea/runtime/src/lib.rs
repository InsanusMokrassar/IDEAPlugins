mod bootstrap;
mod snapshot;

pub use bootstrap::{Bundle, MAX_ARCHIVE_BYTES};
pub use snapshot::{Snapshot, SnapshotData, SourceLocation, valid_path};

use openidea_plugin::views::{View, ViewEvent, Viewport, Views};
use openidea_plugin::{Context, Error, Event, EventKind, Invocation, Plugin, Project, host};
use serde::Deserialize;
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::collections::BTreeMap;
use std::marker::PhantomData;

// The host limits web messages to 8 MiB. Leave room for the envelope and JSON escaping.
const MAX_GRAPH_BYTES: usize = 6 * 1024 * 1024;

/// The analyzer-specific seam: graph data, CLI options and optional command handling.
pub trait Analyzer: Sized + 'static {
    type Data: SnapshotData;

    const VIEW: &'static str;
    const TITLE: &'static str;
    const MAIN_CLASS: &'static str;
    const JAVA_VERSION: &'static str;
    const SOURCE_LABEL: &'static str;
    /// Extensions without the leading dot, for example `["kt", "kts"]`.
    const SOURCE_EXTENSIONS: &'static [&'static str];
    const TASK_TITLE: &'static str = Self::TITLE;
    /// Semantic analyzers need the project's source sets and resolved compile classpaths.
    const PROJECT_MODEL: bool = false;

    /// Production adapters embed their build-generated analyzer; native test adapters may omit it.
    fn bundle() -> Option<Bundle> {
        None
    }

    /// Only analyzer arguments; the runtime supplies Java's encoding, classpath and main class.
    /// `options` contains the extra fields from the web request, or a command's explicit options.
    fn arguments(ctx: &Invocation, root: &str, options: &Value) -> Result<Vec<String>, Error>;

    /// Runs before the default `show` command. Returning `None` uses normal dispatch.
    fn command(
        _runtime: &mut Runtime<Self>,
        _id: &str,
        _ctx: &Invocation,
        _arg: Option<&str>,
    ) -> Option<Result<Option<String>, Error>> {
        None
    }
}

pub struct Runtime<A: Analyzer> {
    snapshots: BTreeMap<String, Snapshot<A::Data>>,
    // The host broadcasts web messages to every window. A page accepts only its own clientId.
    clients: BTreeMap<String, String>,
    analyzer: PhantomData<A>,
}

impl<A: Analyzer> Default for Runtime<A> {
    fn default() -> Self {
        Self {
            snapshots: BTreeMap::new(),
            clients: BTreeMap::new(),
            analyzer: PhantomData,
        }
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Request {
    client_id: String,
    op: String,
    location: Option<SourceLocation>,
    #[serde(flatten)]
    options: serde_json::Map<String, Value>,
}

pub fn fingerprint(text: &str) -> String {
    // Editors and PSI omit the file BOM; a closed-file host read can still include it.
    let text = text.strip_prefix('\u{feff}').unwrap_or(text);
    Sha256::digest(text.replace("\r\n", "\n").replace('\r', "\n").as_bytes())
        .iter()
        .map(|byte| format!("{byte:02x}"))
        .collect()
}

pub fn setting<T: serde::de::DeserializeOwned>(key: &str) -> Option<T> {
    host::setting(key).and_then(|value| serde_json::from_str(&value).ok())
}

fn setup<A: Analyzer>() -> String {
    if A::bundle().is_some() {
        return format!(
            "The analyzer is bundled with this plugin. Save your files and Refresh. Allow Java {}+ in the plugin's process permissions.",
            A::JAVA_VERSION
        );
    }
    format!(
        "Set Analyzer directory in Settings > {} to the unpacked CLI directory containing lib/, then Refresh. Java {}+ is required.",
        A::TITLE,
        A::JAVA_VERSION
    )
}

fn stale<A: Analyzer>() -> String {
    format!(
        "{} sources changed. Save all files and Refresh before navigating.",
        A::SOURCE_LABEL
    )
}

/// Interpret the host's paths, not the WASI guest's platform. Never invoke a shell.
pub fn java_args<A: Analyzer>(
    directory: &str,
    analyzer_args: Vec<String>,
) -> Result<Vec<String>, Error> {
    let directory = directory.trim();
    if !valid_classpath_directory(directory) {
        return Err(Error::Invalid(format!(
            "{} The path must be absolute and contain no classpath separator or wildcard.",
            setup::<A>()
        )));
    }
    let mut args = vec![
        "-Dfile.encoding=UTF-8".into(),
        "-cp".into(),
        format!("{}/lib/*", directory.trim_end_matches(['/', '\\'])),
        A::MAIN_CLASS.into(),
    ];
    args.extend(analyzer_args);
    Ok(args)
}

fn valid_classpath_directory(directory: &str) -> bool {
    let windows = directory.as_bytes().get(1) == Some(&b':')
        && directory
            .as_bytes()
            .first()
            .is_some_and(u8::is_ascii_alphabetic)
        && directory
            .as_bytes()
            .get(2)
            .is_some_and(|c| matches!(c, b'/' | b'\\'));
    let absolute = directory.starts_with('/') || directory.starts_with("\\\\") || windows;
    let separator = if windows || directory.starts_with("\\\\") {
        ';'
    } else {
        ':'
    };
    absolute && !directory.contains(['\0', '\n', '\r', '*', separator])
}

fn normalized(path: &str) -> String {
    let path = path.replace('\\', "/");
    let path = path
        .strip_prefix("//?/UNC/")
        .map(|p| format!("//{p}"))
        .unwrap_or_else(|| path.strip_prefix("//?/").unwrap_or(&path).to_owned());
    if path.as_bytes().get(1) == Some(&b':') || path.starts_with("//") {
        path.to_lowercase()
    } else {
        path
    }
}

pub fn contains(root: &str, path: &str) -> bool {
    let root = normalized(root);
    let path = normalized(path);
    path.strip_prefix(root.trim_end_matches('/'))
        .is_some_and(|rest| rest.starts_with('/'))
}

fn source_file<A: Analyzer>(path: &str) -> bool {
    A::SOURCE_EXTENSIONS
        .iter()
        .any(|extension| path.ends_with(&format!(".{extension}")))
}

fn ensure_saved<A: Analyzer>(root: &str) -> Result<(), Error> {
    if host::open_editors()?.iter().any(|editor| {
        editor.dirty && source_file::<A>(&editor.path) && contains(root, &editor.path)
    }) {
        return Err(Error::Failed(format!(
            "Save all {} files before refreshing or navigating. The analyzer reads files on disk.",
            A::SOURCE_LABEL
        )));
    }
    Ok(())
}

fn status<A: Analyzer>(client: &str, state: &str, message: &str) -> Result<(), Error> {
    host::post_view_message(
        A::VIEW,
        &json!({"op": "status", "clientId": client, "state": state, "message": message})
            .to_string(),
    )
}

fn model_setup(client: &str) -> Result<Value, Error> {
    let directory = host::fs::plugin_dir()?;
    let path = format!(
        "{}/export-model.gradle",
        directory.trim_end_matches(['/', '\\'])
    );
    host::fs::write_file(&path, include_str!("../../gradle/export-model.gradle"))?;
    let windows = path.as_bytes().get(1) == Some(&b':') || path.starts_with("\\\\");
    let (wrapper, quoted, shell) = if windows {
        (
            ".\\gradlew.bat",
            format!("'{}'", path.replace('\'', "''")),
            "PowerShell",
        )
    } else {
        (
            "./gradlew",
            format!("'{}'", path.replace('\'', "'\\''")),
            "terminal",
        )
    };
    Ok(json!({
        "op": "setup", "clientId": client, "scriptPath": path, "shell": shell,
        "command": format!("{wrapper} --init-script {quoted} exportOpenIdeaAnalysis --no-configuration-cache"),
        "message": "Run this command in the project root, then Refresh. Run it again after changing dependencies or source sets.",
    }))
}

impl<A: Analyzer> Runtime<A> {
    pub fn snapshot(&self, root: &str) -> Option<&Snapshot<A::Data>> {
        self.snapshots.get(root)
    }

    fn send_graph(&self, client: &str, root: &str) -> Result<(), Error> {
        match self.snapshots.get(root) {
            Some(snapshot) => host::post_view_message(
                A::VIEW,
                &json!({
                    "op": "graph", "clientId": client, "project": root,
                    "graph": snapshot.graph, "stale": snapshot.stale,
                })
                .to_string(),
            ),
            None => status::<A>(client, "idle", &setup::<A>()),
        }
    }

    pub fn invalidate(&mut self, root: &str) {
        if let Some(snapshot) = self.snapshots.get_mut(root) {
            snapshot.stale = true;
            for (client, project) in &self.clients {
                if project == root {
                    let _ = status::<A>(client, "stale", &stale::<A>());
                }
            }
        }
    }

    /// Analyze the invoking project's saved files and update all its mounted pages.
    pub fn refresh(&mut self, ctx: &Invocation, options: &Value) -> Result<(), Error> {
        let project = ctx
            .project()
            .ok_or_else(|| Error::Invalid(format!("Open a {} project first.", A::SOURCE_LABEL)))?;
        let root = project.root()?;
        self.analyze(ctx, &project, &root, options)?;
        for (client, client_root) in &self.clients {
            if client_root == &root {
                self.send_graph(client, &root)?;
            }
        }
        Ok(())
    }

    fn analyze(
        &mut self,
        ctx: &Invocation,
        project: &Project,
        root: &str,
        options: &Value,
    ) -> Result<(), Error> {
        // Invalidate before doing anything that can fail; failed Refresh never leaves navigable old data.
        self.invalidate(root);
        ensure_saved::<A>(root)?;
        // A host task extends the invocation to OpenIDEA's 60-second background budget.
        let task = host::begin_task(A::TASK_TITLE, true);
        let arguments = A::arguments(ctx, root, options)?;
        let bundle = A::bundle();
        let args = match bundle {
            Some(bundle) => bundle.prepare(A::MAIN_CLASS, &arguments, &task, false)?,
            None => {
                let directory: String = setting("analyzerDirectory").unwrap_or_default();
                java_args::<A>(&directory, arguments.clone())?
            }
        };
        let launch = |args: &[String]| {
            project.run_process("java", args, None).map_err(|error| {
            let hint = if bundle.is_some() {
                format!("Allow Java {}+ in Settings > Plugins > Permissions. A project-specific Java permission takes precedence.", A::JAVA_VERSION)
            } else {
                format!("Check the Java {}+ process permission and Analyzer directory.", A::JAVA_VERSION)
            };
            Error::Failed(format!("Cannot run the analyzer: {error}. {hint}"))
        })
        };
        let mut output = launch(&args)?;
        if let Some(bundle) = bundle
            && output.status == Some(bootstrap::RETRY_EXIT)
            && output
                .stderr
                .lines()
                .any(|line| line.starts_with(bootstrap::RETRY_PREFIX))
        {
            // Repair deleted/corrupt cached chunks once without requiring a path or manual unzip.
            let args = bundle.prepare(A::MAIN_CLASS, &arguments, &task, true)?;
            output = launch(&args)?;
        }
        if task.is_cancelled() {
            return Err(Error::Cancelled);
        }
        if output.status != Some(0) {
            let reason: String = output.stderr.chars().take(2000).collect();
            if bundle.is_some() && reason.contains("UnsupportedClassVersionError") {
                return Err(Error::Failed(format!(
                    "The bundled analyzer requires Java {}+. Select a compatible Java executable in Settings > Plugins > Permissions for this project. {reason}",
                    A::JAVA_VERSION
                )));
            }
            return Err(Error::Failed(format!(
                "Analyzer exited with {:?}: {reason}",
                output.status
            )));
        }
        if output.stdout.len() > MAX_GRAPH_BYTES {
            return Err(Error::Failed("The graph exceeds the OpenIDEA view size limit (6 MiB). Analyze a smaller project.".into()));
        }
        let graph = A::Data::parse(&output.stdout)?;
        ensure_saved::<A>(root)?;
        // These hashes came from the very strings the CLI parsed, not a second disk read.
        // Comparing the host's text also catches unsaved buffers in other project windows.
        for (path, expected) in graph.source_hashes() {
            if task.is_cancelled() {
                return Err(Error::Cancelled);
            }
            if fingerprint(&project.read_file(path)?) != *expected {
                return Err(Error::Failed(stale::<A>()));
            }
        }
        self.snapshots.insert(
            root.to_owned(),
            Snapshot {
                graph,
                stale: false,
            },
        );
        Ok(())
    }

    pub fn open_source(
        &mut self,
        project: &Project,
        root: &str,
        location: &SourceLocation,
    ) -> Result<(), Error> {
        ensure_saved::<A>(root)?;
        let snapshot = self
            .snapshots
            .get(root)
            .ok_or_else(|| Error::Failed("Refresh the diagram first.".into()))?;
        if snapshot.stale {
            return Err(Error::Failed(stale::<A>()));
        }
        // The web page can request only an exact location from this project's current graph.
        if !snapshot
            .graph
            .locations()
            .into_iter()
            .any(|known| known == location)
        {
            return Err(Error::Invalid(
                "The location does not belong to this diagram.".into(),
            ));
        }
        let text = project.read_file(&location.path);
        if text.as_ref().ok().map(|text| fingerprint(text))
            != snapshot.graph.source_hashes().get(&location.path).cloned()
        {
            self.invalidate(root);
            return Err(Error::Failed(stale::<A>()));
        }
        // Model/build-file edits can change resolution even if the selected source is identical.
        for (path, expected) in snapshot.graph.source_hashes() {
            if !source_file::<A>(path)
                && project
                    .read_file(path)
                    .ok()
                    .as_deref()
                    .map(fingerprint)
                    .as_ref()
                    != Some(expected)
            {
                self.invalidate(root);
                return Err(Error::Failed(
                    "Project configuration changed. Export the project model again and Refresh."
                        .into(),
                ));
            }
        }
        host::open_location(
            &format!("{}/{}", root.trim_end_matches(['/', '\\']), location.path),
            location.line - 1,
            location.column - 1,
        )
    }

    fn request(&mut self, request: &Request, ctx: &Invocation) -> Result<(), Error> {
        let project = ctx
            .project()
            .ok_or_else(|| Error::Invalid(format!("Open a {} project first.", A::SOURCE_LABEL)))?;
        let root = project.root()?;
        if request.op == "ready" {
            self.clients.insert(request.client_id.clone(), root.clone());
            if ensure_saved::<A>(&root).is_err() {
                self.invalidate(&root);
            }
            return self.send_graph(&request.client_id, &root);
        }
        // A mounted web page outlives the host's idle reclamation of this Wasm instance.
        // Explicit Refresh can rebind it using the invoking window's authoritative project.
        if request.op == "refresh" || request.op == "setup" && A::PROJECT_MODEL {
            self.clients.insert(request.client_id.clone(), root.clone());
        } else if self.clients.get(&request.client_id) != Some(&root) {
            return Err(Error::Invalid(
                "The view's project changed or the plugin was unloaded. Refresh the diagram."
                    .into(),
            ));
        }
        match request.op.as_str() {
            "setup" if A::PROJECT_MODEL => {
                host::post_view_message(A::VIEW, &model_setup(&request.client_id)?.to_string())
            }
            "refresh" => {
                self.invalidate(&root);
                status::<A>(
                    &request.client_id,
                    "loading",
                    &format!("Analyzing saved {} sources…", A::SOURCE_LABEL),
                )?;
                self.refresh(ctx, &Value::Object(request.options.clone()))
            }
            "open" => self.open_source(
                &project,
                &root,
                request
                    .location
                    .as_ref()
                    .ok_or_else(|| Error::Invalid("Missing source location.".into()))?,
            ),
            _ => Err(Error::Invalid("Unknown diagram action.".into())),
        }
    }
}

impl<A: Analyzer> Plugin for Runtime<A> {
    fn activate(&mut self, _ctx: &Context) -> Result<(), Error> {
        let mut patterns: Vec<String> = A::SOURCE_EXTENSIONS
            .iter()
            .flat_map(|extension| [format!("*.{extension}"), format!("**/*.{extension}")])
            .collect();
        if A::PROJECT_MODEL {
            patterns.extend(
                [
                    "**/*.json",
                    "**/*.gradle",
                    "**/*.gradle.kts",
                    "**/gradle.properties",
                    "**/libs.versions.toml",
                ]
                .map(str::to_owned),
            );
        }
        let paths: Vec<&str> = patterns.iter().map(String::as_str).collect();
        host::subscribe_paths("document-changed", &paths)?;
        host::subscribe(EventKind::FileSaved)?;
        host::subscribe(EventKind::FilesChanged)?;
        host::subscribe(EventKind::SettingsChanged)
    }

    fn run_command(
        &mut self,
        id: &str,
        ctx: &Invocation,
        arg: Option<&str>,
    ) -> Result<Option<String>, Error> {
        if let Some(result) = A::command(self, id, ctx, arg) {
            return result;
        }
        match id {
            "show" => {
                host::reveal_view(A::VIEW)?;
                Ok(None)
            }
            _ => Err(Error::NotFound(format!("command {id}"))),
        }
    }

    fn handle_events(&mut self, events: &[Event], _ctx: &Invocation) {
        let roots: Vec<String> = self.snapshots.keys().cloned().collect();
        for root in roots {
            let changed = events.iter().any(|event| {
                let relevant = |path: &str| {
                    contains(&root, path)
                        && (source_file::<A>(path)
                            || self.snapshots.get(&root).is_some_and(|snapshot| {
                                snapshot.graph.source_hashes().keys().any(|known| {
                                    normalized(path)
                                        == normalized(&format!(
                                            "{}/{}",
                                            root.trim_end_matches(['/', '\\']),
                                            known
                                        ))
                                })
                            }))
                };
                match event {
                    Event::DocumentChanged(change) => relevant(&change.path),
                    Event::FileSaved(path) => relevant(path),
                    Event::FilesChanged(changes) => changes
                        .created
                        .iter()
                        .chain(&changes.modified)
                        .chain(&changes.removed)
                        .any(|path| relevant(path)),
                    Event::Other { kind, .. } => kind == "settings-changed",
                    _ => false,
                }
            });
            if changed {
                self.invalidate(&root);
            }
        }
    }
}

impl<A: Analyzer> Views for Runtime<A> {
    fn render(
        &mut self,
        view: &str,
        _viewport: Option<Viewport>,
        _ctx: &Invocation,
    ) -> Result<View, Error> {
        if view != A::VIEW {
            return Err(Error::NotFound(view.into()));
        }
        Ok(View::message(&format!(
            "{} uses the packaged web view.",
            A::TITLE
        )))
    }

    fn handle(&mut self, view: &str, event: ViewEvent, ctx: &Invocation) -> Result<(), Error> {
        if view != A::VIEW {
            return Err(Error::NotFound(view.into()));
        }
        let ViewEvent::Message(message) = event else {
            return Ok(());
        };
        let request: Request =
            serde_json::from_str(&message).map_err(|error| Error::Invalid(error.to_string()))?;
        if request.client_id.is_empty() || request.client_id.len() > 128 {
            return Err(Error::Invalid("Invalid view client ID.".into()));
        }
        if let Err(error) = self.request(&request, ctx) {
            // Failures belong to the page that made the request; do not leave it showing Loading.
            status::<A>(&request.client_id, "error", &error.to_string())?;
        }
        Ok(())
    }
}
