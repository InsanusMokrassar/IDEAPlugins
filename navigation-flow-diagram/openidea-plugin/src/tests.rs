use super::*;
use openidea_plugin::mock::MockHost;
use openidea_plugin::views::{ViewEvent, Views};
use openidea_plugin::{DocumentChanged, Event, FilesChanged, Plugin, ProcessOutput};
use openidea_runtime::{SnapshotData, contains, java_args};
use serde_json::{Value, json};

fn location() -> Value {
    json!({"path": "src/Screens.kt", "offset": 18, "line": 2, "column": 4})
}

fn output() -> String {
    json!({
        "configurations": [{"name": "demo.Home", "declaration": location()}],
        "views": [{"viewName": "demo.HomeView", "configName": "demo.Home", "declaration": location(), "registration": null}],
        "transitions": [
            {"sourceConfig": "demo.Home", "targetConfig": null, "operation": "pop", "kind": "BACK", "location": location()},
            {"sourceConfig": null, "targetConfig": "demo.Home", "operation": "push", "kind": "NAVIGATION", "location": location()}
        ],
        "diagnostics": [{"location": location(), "message": "Unresolved source"}],
        "sourceHashes": {"src/Screens.kt": "50bf90b4b5137a78956efe8fc15261ad18dabe57200a8968f1c704a8bf60a114"}
    }).to_string()
}

fn configured() -> (MockHost, NavigationFlowDiagram) {
    let host = MockHost::install().with_capabilities(&[
        "project.read",
        "editor.read",
        "process:java",
        "events",
    ]);
    host.set_setting("analyzerDirectory", r#""/tools/navigation flow""#);
    host.add_file("src/Screens.kt", "package demo\n   class Home\n");
    host.on_process("java", |_, _| {
        Ok(ProcessOutput {
            status: Some(0),
            stdout: output(),
            stderr: String::new(),
        })
    });
    let mut plugin = NavigationFlowDiagram::default();
    plugin
        .activate(&host.context("dev.inmo.openidea.navigation.flow.diagram"))
        .unwrap();
    send(&mut plugin, &host, "page", json!({"op": "ready"}));
    (host, plugin)
}

fn send(plugin: &mut NavigationFlowDiagram, host: &MockHost, client: &str, mut message: Value) {
    message["clientId"] = json!(client);
    plugin
        .handle(
            VIEW,
            ViewEvent::Message(message.to_string()),
            &host.invocation(),
        )
        .unwrap();
}

fn last_message(host: &MockHost) -> Value {
    serde_json::from_str(&host.view_messages().last().unwrap().1).unwrap()
}

#[test]
fn analyzer_launch_preserves_arguments_and_delivers_graph_then_opens_utf16_position() {
    let (host, mut plugin) = configured();
    host.set_setting("includeTests", "true");
    send(&mut plugin, &host, "page", json!({"op": "refresh"}));
    let runs = host.process_runs();
    assert_eq!(runs.len(), 1);
    assert_eq!(runs[0].program, "java");
    assert_eq!(runs[0].cwd.as_deref(), Some("/project"));
    assert_eq!(
        runs[0].args,
        [
            "-Dfile.encoding=UTF-8",
            "-cp",
            "/tools/navigation flow/lib/*",
            MAIN,
            "--format",
            "json",
            "--source-hashes",
            "--include-tests",
            "--",
            "/project"
        ]
    );
    let message = last_message(&host);
    assert_eq!(message["clientId"], "page");
    assert_eq!(message["project"], "/project");
    assert_eq!(message["stale"], false);
    assert_eq!(
        message["graph"]["transitions"][0]["targetConfig"],
        Value::Null
    );
    send(
        &mut plugin,
        &host,
        "page",
        json!({"op": "open", "location": location()}),
    );
    assert_eq!(
        host.opened_locations(),
        [("/project/src/Screens.kt".into(), 1, 3)]
    );
}

#[test]
fn host_paths_and_classpath_are_platform_independent() {
    for path in [
        r"C:\Tools\Navigation Flow",
        "C:/Tools/Navigation Flow",
        r"\\server\share\navigation",
    ] {
        assert!(java_args::<Navigation>(path, vec![]).is_ok(), "{path}");
    }
    for path in [
        "",
        "relative/path",
        "~/tools",
        "C:relative",
        "/tools:other",
        "C:/tools;other",
        "/tools/*",
        "/tools\nother",
    ] {
        assert!(java_args::<Navigation>(path, vec![]).is_err(), "{path}");
    }
    assert!(contains("C:/Projects/App", r"\\?\C:\Projects\App\File.kt"));
    assert!(contains("/", "/src/File.kt"));
    assert!(!contains("/project", "/project-other/File.kt"));
}

#[test]
fn edits_invalidate_the_snapshot_and_block_source_navigation() {
    let (host, mut plugin) = configured();
    send(&mut plugin, &host, "page", json!({"op": "refresh"}));
    plugin.handle_events(
        &[Event::DocumentChanged(DocumentChanged {
            path: "/project/src/New.kt".into(),
            ..Default::default()
        })],
        &host.invocation(),
    );
    assert_eq!(last_message(&host)["state"], "stale");
    send(
        &mut plugin,
        &host,
        "page",
        json!({"op": "open", "location": location()}),
    );
    assert!(host.opened_locations().is_empty());
    assert_eq!(last_message(&host)["state"], "error");
}

#[test]
fn disk_changes_and_removals_invalidate_without_editor_events() {
    let (host, mut plugin) = configured();
    send(&mut plugin, &host, "page", json!({"op": "refresh"}));
    host.add_file("src/Screens.kt", "// moved\npackage demo\nclass Home");
    send(
        &mut plugin,
        &host,
        "page",
        json!({"op": "open", "location": location()}),
    );
    assert!(host.opened_locations().is_empty());
    assert!(plugin.snapshot("/project").unwrap().stale);
    host.add_file("src/Screens.kt", "package demo\n   class Home\n");
    send(&mut plugin, &host, "page", json!({"op": "refresh"}));
    plugin.handle_events(
        &[Event::FilesChanged(FilesChanged {
            removed: vec!["/project/src/Other.kt".into()],
            ..Default::default()
        })],
        &host.invocation(),
    );
    assert!(plugin.snapshot("/project").unwrap().stale);
}

#[test]
fn concurrent_save_and_other_window_buffers_cannot_validate_old_analyzer_locations() {
    let (host, mut plugin) = configured();
    // Java's JSON refers to the old content, but the host now sees newer saved or unsaved text.
    // There is deliberately no delivered change event: consumed-input hashes must reject it.
    host.add_file(
        "src/Screens.kt",
        "// inserted during analysis\npackage demo\n   class Home\n",
    );
    send(&mut plugin, &host, "page", json!({"op": "refresh"}));
    assert_eq!(last_message(&host)["state"], "error");
    assert!(plugin.snapshot("/project").is_none());
    assert!(host.opened_locations().is_empty());
}

#[test]
fn bom_disk_text_and_decoded_editor_text_accept_the_same_snapshot() {
    let (host, mut plugin) = configured();
    host.add_file(
        "src/Screens.kt",
        "\u{feff}package demo\r\n   class Home\r\n",
    );
    send(&mut plugin, &host, "page", json!({"op": "refresh"}));
    assert_eq!(last_message(&host)["op"], "graph");
    assert!(!plugin.snapshot("/project").unwrap().stale);
    send(
        &mut plugin,
        &host,
        "page",
        json!({"op": "open", "location": location()}),
    );
    host.add_file("src/Screens.kt", "package demo\n   class Home\n");
    send(
        &mut plugin,
        &host,
        "page",
        json!({"op": "open", "location": location()}),
    );
    assert_eq!(
        host.opened_locations(),
        [
            ("/project/src/Screens.kt".into(), 1, 3),
            ("/project/src/Screens.kt".into(), 1, 3),
        ]
    );
    // A BOM character inside the source is still a content change.
    host.add_file("src/Screens.kt", "package demo\n   class \u{feff}Home\n");
    send(
        &mut plugin,
        &host,
        "page",
        json!({"op": "open", "location": location()}),
    );
    assert!(plugin.snapshot("/project").unwrap().stale);
    assert_eq!(host.opened_locations().len(), 2);
}

#[test]
fn hashes_cover_unreferenced_inputs_and_ignore_only_newline_encoding() {
    let (host, mut plugin) = configured();
    host.add_file("src/Screens.kt", "package demo\r\n   class Home\r\n");
    send(&mut plugin, &host, "page", json!({"op": "refresh"}));
    assert_eq!(last_message(&host)["op"], "graph");
    assert!(last_message(&host)["graph"].get("sourceHashes").is_none());
    host.on_process("java", |_, _| {
        let mut graph: Value = serde_json::from_str(&output()).unwrap();
        graph["sourceHashes"]["src/Unreferenced.kt"] =
            json!("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
        Ok(ProcessOutput {
            status: Some(0),
            stdout: graph.to_string(),
            stderr: String::new(),
        })
    });
    host.add_file("src/Unreferenced.kt", "changed after analysis");
    send(&mut plugin, &host, "page", json!({"op": "refresh"}));
    assert!(plugin.snapshot("/project").unwrap().stale);
    assert_eq!(last_message(&host)["state"], "error");
}

#[test]
fn unsaved_kotlin_is_refused_before_starting_java_or_navigating() {
    let (host, mut plugin) = configured();
    host.open_editor("/project/src/Screens.kt", "kotlin", "class Home", &[]);
    host.type_in_editor(" // changed");
    send(&mut plugin, &host, "page", json!({"op": "refresh"}));
    assert!(host.process_runs().is_empty());
    assert_eq!(last_message(&host)["state"], "error");
    assert!(
        last_message(&host)["message"]
            .as_str()
            .unwrap()
            .contains("Save all Kotlin")
    );
}

#[test]
fn kotlin_scripts_are_also_tracked_as_analyzer_inputs() {
    let (host, mut plugin) = configured();
    send(&mut plugin, &host, "page", json!({"op": "refresh"}));
    plugin.handle_events(
        &[Event::FileSaved("/project/navigation.kts".into())],
        &host.invocation(),
    );
    assert!(plugin.snapshot("/project").unwrap().stale);
    host.open_editor(
        "/project/navigation.kts",
        "kotlin",
        "push(HomeConfig())",
        &[],
    );
    host.type_in_editor(" // changed");
    let previous_runs = host.process_runs().len();
    send(&mut plugin, &host, "page", json!({"op": "refresh"}));
    assert_eq!(host.process_runs().len(), previous_runs);
    assert_eq!(last_message(&host)["state"], "error");
}

#[test]
fn failed_refresh_never_leaves_old_graph_navigable() {
    let (host, mut plugin) = configured();
    send(&mut plugin, &host, "page", json!({"op": "refresh"}));
    host.on_process("java", |_, _| {
        Ok(ProcessOutput {
            status: Some(1),
            stdout: "{}".into(),
            stderr: "UnsupportedClassVersionError".into(),
        })
    });
    send(&mut plugin, &host, "page", json!({"op": "refresh"}));
    assert_eq!(last_message(&host)["state"], "error");
    assert!(
        last_message(&host)["message"]
            .as_str()
            .unwrap()
            .contains("UnsupportedClassVersionError")
    );
    assert!(plugin.snapshot("/project").unwrap().stale);
    send(
        &mut plugin,
        &host,
        "page",
        json!({"op": "open", "location": location()}),
    );
    assert!(host.opened_locations().is_empty());
}

#[test]
fn locations_must_be_valid_and_present_in_current_graph() {
    let (host, mut plugin) = configured();
    send(&mut plugin, &host, "page", json!({"op": "refresh"}));
    let mut forged = location();
    forged["line"] = json!(10);
    send(
        &mut plugin,
        &host,
        "page",
        json!({"op": "open", "location": forged}),
    );
    assert!(host.opened_locations().is_empty());
    for path in [
        "../outside.kt",
        "/outside.kt",
        "C:/outside.kt",
        r"..\outside.kt",
        "src/../outside.kt",
    ] {
        let mut graph: Value = serde_json::from_str(&output()).unwrap();
        graph["configurations"][0]["declaration"]["path"] = json!(path);
        assert!(Graph::parse(&graph.to_string()).is_err(), "{path}");
    }
    let mut graph: Value = serde_json::from_str(&output()).unwrap();
    graph["configurations"][0]["declaration"]["line"] = json!(0);
    assert!(Graph::parse(&graph.to_string()).is_err());
    assert!(Graph::parse("{}").is_err());
}

#[test]
fn project_windows_are_isolated_and_reopened_view_recovers_cached_graph() {
    let (host, mut plugin) = configured();
    send(&mut plugin, &host, "page", json!({"op": "refresh"}));
    host.set_project_root(Some("/another"));
    send(&mut plugin, &host, "other-page", json!({"op": "ready"}));
    assert_eq!(last_message(&host)["clientId"], "other-page");
    assert_eq!(last_message(&host)["state"], "idle");
    send(
        &mut plugin,
        &host,
        "page",
        json!({"op": "open", "location": location()}),
    );
    assert!(host.opened_locations().is_empty());
    assert_eq!(last_message(&host)["state"], "error");
    host.set_project_root(Some("/project"));
    send(&mut plugin, &host, "reopened-page", json!({"op": "ready"}));
    assert_eq!(last_message(&host)["op"], "graph");
    assert_eq!(last_message(&host)["clientId"], "reopened-page");
    plugin.handle_events(
        &[Event::FileSaved("/another/A.kt".into())],
        &host.invocation(),
    );
    assert!(!plugin.snapshot("/project").unwrap().stale);
}

#[test]
fn missing_project_and_missing_setup_reach_the_requesting_page() {
    let (host, mut plugin) = configured();
    host.set_setting("analyzerDirectory", "\"\"");
    send(&mut plugin, &host, "page", json!({"op": "refresh"}));
    assert!(host.process_runs().is_empty());
    assert_eq!(last_message(&host)["state"], "error");
    host.set_project_root(None);
    send(&mut plugin, &host, "no-project", json!({"op": "ready"}));
    assert_eq!(last_message(&host)["clientId"], "no-project");
    assert!(
        last_message(&host)["message"]
            .as_str()
            .unwrap()
            .contains("Open a Kotlin project")
    );
}

#[test]
fn refresh_recovers_after_idle_reclamation_and_project_switch() {
    let (host, mut plugin) = configured();
    send(&mut plugin, &host, "page", json!({"op": "refresh"}));
    let mut plugin = NavigationFlowDiagram::default();
    plugin
        .activate(&host.context("dev.inmo.openidea.navigation.flow.diagram"))
        .unwrap();
    send(&mut plugin, &host, "page", json!({"op": "refresh"}));
    assert_eq!(last_message(&host)["op"], "graph");
    host.set_project_root(Some("/different-project"));
    send(&mut plugin, &host, "page", json!({"op": "refresh"}));
    assert_eq!(last_message(&host)["project"], "/different-project");
}

#[test]
#[ignore = "requires the built CLI; run after :navigation-flow-diagram:cli:installDist"]
fn real_cli_round_trip() {
    let directory = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../cli/build/install/navigation-flow-diagram")
        .canonicalize()
        .expect("build the CLI with Gradle first");
    let project =
        std::env::temp_dir().join(format!("navigation-openidea-smoke-{}", std::process::id()));
    std::fs::create_dir_all(&project).unwrap();
    let source = "package sample\n\
        import dev.inmo.navigation.core.NavigationNode\n\
        import dev.inmo.navigation.core.NavigationChain\n\
        import dev.inmo.navigation.mvvm.compose.ComposeView\n\
        interface Base\n\
        class HomeConfig : Base\n\
        class DetailConfig : Base\n\
        class DetailView(chain: NavigationChain<Base>, config: DetailConfig) : ComposeView<DetailConfig, Base, VM>(config, chain)\n\
        fun go(node: NavigationNode<HomeConfig, Base>) { node.chain.push(DetailConfig()); node.chain.pop() }\n";
    std::fs::write(project.join("Screens.kt"), source).unwrap();
    let host = MockHost::install().with_capabilities(&[
        "project.read",
        "editor.read",
        "process:java",
        "events",
    ]);
    let root = project.to_str().unwrap();
    host.set_project_root(Some(root));
    host.set_setting(
        "analyzerDirectory",
        &json!(directory.to_str().unwrap()).to_string(),
    );
    host.add_file("Screens.kt", source);
    host.on_process("java", |args, _| {
        let result = std::process::Command::new("java")
            .args(args)
            .output()
            .unwrap();
        Ok(ProcessOutput {
            status: result.status.code(),
            stdout: String::from_utf8(result.stdout).unwrap(),
            stderr: String::from_utf8(result.stderr).unwrap(),
        })
    });
    let mut plugin = NavigationFlowDiagram::default();
    send(&mut plugin, &host, "real-cli", json!({"op": "refresh"}));
    let message = last_message(&host);
    assert_eq!(message["op"], "graph", "{message}");
    let snapshot = plugin.snapshot(root).unwrap();
    assert_eq!(snapshot.graph.views[0].view_name, "sample.DetailView");
    assert_eq!(snapshot.graph.transitions.len(), 2);
    let transition = &snapshot.graph.transitions[0];
    assert_eq!(
        transition.source_config.as_deref(),
        Some("sample.HomeConfig")
    );
    assert_eq!(
        transition.target_config.as_deref(),
        Some("sample.DetailConfig")
    );
    let location = transition.location.clone();
    send(
        &mut plugin,
        &host,
        "real-cli",
        json!({"op": "open", "location": location}),
    );
    assert_eq!(
        host.opened_locations(),
        [(
            format!("{root}/Screens.kt"),
            location.line - 1,
            location.column - 1
        )]
    );
    std::fs::remove_file(project.join("Screens.kt")).unwrap();
    std::fs::remove_dir(project).unwrap();
}

#[test]
fn captured_configuration_changes_invalidate_navigation_even_without_a_file_event() {
    let (host, mut plugin) = configured();
    host.add_file(".openidea/analysis.json", "model one");
    host.on_process("java", |_, _| {
        let mut graph: Value = serde_json::from_str(&output()).unwrap();
        graph["sourceHashes"][".openidea/analysis.json"] =
            json!(openidea_runtime::fingerprint("model one"));
        Ok(ProcessOutput {
            status: Some(0),
            stdout: graph.to_string(),
            stderr: String::new(),
        })
    });
    send(&mut plugin, &host, "page", json!({"op": "refresh"}));
    assert_eq!(last_message(&host)["op"], "graph");
    host.add_file(".openidea/analysis.json", "model two");
    send(
        &mut plugin,
        &host,
        "page",
        json!({"op": "open", "location": location()}),
    );
    assert_eq!(last_message(&host)["state"], "error");
    assert!(
        last_message(&host)["message"]
            .as_str()
            .unwrap()
            .contains("configuration changed")
    );
    assert!(plugin.snapshot("/project").unwrap().stale);
}

#[test]
fn saved_captured_configuration_file_invalidates_the_view() {
    let (host, mut plugin) = configured();
    host.add_file("build.gradle", "dependencies {}");
    host.on_process("java", |_, _| {
        let mut graph: Value = serde_json::from_str(&output()).unwrap();
        graph["sourceHashes"]["build.gradle"] =
            json!(openidea_runtime::fingerprint("dependencies {}"));
        Ok(ProcessOutput {
            status: Some(0),
            stdout: graph.to_string(),
            stderr: String::new(),
        })
    });
    send(&mut plugin, &host, "page", json!({"op": "refresh"}));
    plugin.handle_events(
        &[Event::FileSaved("/project/build.gradle".into())],
        &host.invocation(),
    );
    assert_eq!(last_message(&host)["state"], "stale");
}
