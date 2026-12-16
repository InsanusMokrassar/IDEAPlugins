use super::*;
use openidea_plugin::mock::MockHost;
use openidea_plugin::views::{ViewEvent, Views};
use openidea_plugin::{DocumentChanged, Event, Plugin, ProcessOutput};
use openidea_runtime::SnapshotData;

const SOURCE: &str = "class Api { void root() { System.gc(); } }\n";
const HASH: &str = "1dccb2fdb313af2fa54bc0c2b20f436a9b3e85e02b0d733ee0eca03357b29fa0";

fn location(offset: u32) -> Value {
    json!({"path": "src/Api.java", "offset": offset, "line": 1, "column": offset + 1})
}

fn output() -> String {
    json!({
        "rootId": "root", "depth": 2, "nodes": [
            {"id":"root", "label":"Api.root()", "location":location(12), "layer":0, "library":false},
            {"id":"library:java.lang.System#gc()", "label":"System.gc()", "location":null, "layer":1, "library":true}
        ],
        "edges":[{"caller":"root", "callee":"library:java.lang.System#gc()", "sites":[{"kind":"CALL", "location":location(25)}]}],
        "truncated":false, "unresolvedCalls":0, "diagnostics":[], "sourceHashes":{"src/Api.java":HASH}
    }).to_string()
}

fn configured() -> (MockHost, FunctionCallGraph) {
    let host = MockHost::install().with_capabilities(&[
        "project.read",
        "editor.read",
        "process:java",
        "events",
    ]);
    // Native tests deliberately omit the embedded Wasm archive.
    host.set_setting("analyzerDirectory", r#""/tools/call graph""#);
    host.add_file("src/Api.java", SOURCE);
    host.open_editor("/project/src/Api.java", "java", SOURCE, &[(0, 18, 0, 18)]);
    host.on_process("java", |args, _| {
        let mut graph: Value = serde_json::from_str(&output()).unwrap();
        let depth = args.windows(2).find(|pair| pair[0] == "--depth").unwrap()[1]
            .parse::<u8>()
            .unwrap();
        graph["depth"] = json!(depth);
        Ok(ProcessOutput {
            status: Some(0),
            stdout: graph.to_string(),
            stderr: String::new(),
        })
    });
    let mut plugin = FunctionCallGraph::default();
    plugin
        .activate(&host.context("dev.inmo.openidea.function.call.graph"))
        .unwrap();
    send(&mut plugin, &host, "page", json!({"op":"ready"}));
    (host, plugin)
}

#[test]
fn show_resets_existing_depth_three_graph_to_default_depth_two() {
    let (host, mut plugin) = configured();
    send(
        &mut plugin,
        &host,
        "page",
        json!({"op":"refresh", "depth":3}),
    );
    assert_eq!(last(&host)["graph"]["depth"], 3);
    plugin
        .run_command("show", &host.invocation(), None)
        .unwrap();
    assert_eq!(last(&host)["graph"]["depth"], 2);
}

fn send(plugin: &mut FunctionCallGraph, host: &MockHost, client: &str, mut message: Value) {
    message["clientId"] = json!(client);
    plugin
        .handle(
            VIEW,
            ViewEvent::Message(message.to_string()),
            &host.invocation(),
        )
        .unwrap();
}

fn last(host: &MockHost) -> Value {
    serde_json::from_str(&host.view_messages().last().unwrap().1).unwrap()
}

#[test]
fn show_reveals_view_and_resolves_invoking_utf16_caret_at_default_depth() {
    let (host, mut plugin) = configured();
    plugin
        .run_command("show", &host.invocation(), None)
        .unwrap();
    assert_eq!(host.revealed_views(), [VIEW]);
    assert_eq!(
        host.process_runs()[0].args,
        [
            "-Dfile.encoding=UTF-8",
            "-cp",
            "/tools/call graph/lib/*",
            MAIN,
            "calls",
            "/project",
            "--file",
            "src/Api.java",
            "--line",
            "1",
            "--column",
            "19",
            "--depth",
            "2",
            "--source-hashes"
        ]
    );
    assert_eq!(last(&host)["op"], "graph");
    assert_eq!(last(&host)["graph"]["depth"], 2);
    assert_eq!(last(&host)["graph"]["nodes"][1]["library"], true);
    assert!(last(&host)["graph"].get("sourceHashes").is_none());
    send(
        &mut plugin,
        &host,
        "page",
        json!({"op":"open", "location":location(25)}),
    );
    assert_eq!(
        host.opened_locations(),
        [("/project/src/Api.java".into(), 0, 25)]
    );
}

#[test]
fn focus_uses_graph_position_depth_and_explicit_model_without_shell_interpolation() {
    let (host, mut plugin) = configured();
    host.set_setting("includeTests", "true");
    host.set_setting("modelPath", r#""configuration/my analysis.json""#);
    send(
        &mut plugin,
        &host,
        "page",
        json!({"op":"refresh", "file":"src/Api.java", "line":1, "column":13, "depth":5}),
    );
    let args = &host.process_runs()[0].args;
    assert!(args.windows(2).any(|pair| pair == ["--column", "13"]));
    assert!(args.windows(2).any(|pair| pair == ["--depth", "5"]));
    assert!(args.contains(&"--include-tests".to_string()));
    assert!(
        args.windows(2)
            .any(|pair| pair == ["--model", "configuration/my analysis.json"])
    );
    assert_eq!(last(&host)["stale"], false);
}

#[test]
fn invalid_focus_positions_and_paths_never_start_java() {
    let (host, mut plugin) = configured();
    for options in [
        json!({"file":"../outside.kt", "line":1, "column":1}),
        json!({"file":"/outside.java", "line":1, "column":1}),
        json!({"file":"src/Api.java", "line":0, "column":1}),
        json!({"file":"src/Api.java", "line":1, "column":1, "depth":6}),
        json!({"file":"src/Api.java", "line":1, "column":1, "depth":1.5}),
        json!({"line":1, "column":1}),
        json!({"file":"build.gradle.kts", "line":1, "column":1}),
    ] {
        assert!(
            Calls::arguments(&host.invocation(), "/project", &options).is_err(),
            "{options}"
        );
    }
    host.set_setting("modelPath", r#""../outside.json""#);
    send(&mut plugin, &host, "page", json!({"op":"refresh"}));
    assert!(host.process_runs().is_empty());
    assert_eq!(last(&host)["state"], "error");
}

#[test]
fn editor_paths_preserve_case_and_handle_host_windows_paths() {
    assert_eq!(relative_source("/", "/src/A.java").unwrap(), "src/A.java");
    assert_eq!(
        relative_source("C:/Projects/App", r"\\?\c:\projects\app\Src\Main.kt").unwrap(),
        "Src/Main.kt"
    );
    assert_eq!(
        relative_source(r"\\server\share\App", r"\\?\UNC\server\share\app\Main.java").unwrap(),
        "Main.java"
    );
    for path in [
        "/project-other/Main.kt",
        "/project/../outside.kt",
        "/other/Main.java",
    ] {
        assert!(relative_source("/project", path).is_err());
    }
}

#[test]
fn java_and_kotlin_edits_invalidate_and_block_navigation() {
    for changed in ["/project/src/Api.java", "/project/src/Other.kt"] {
        let (host, mut plugin) = configured();
        send(&mut plugin, &host, "page", json!({"op":"refresh"}));
        plugin.handle_events(
            &[Event::DocumentChanged(DocumentChanged {
                path: changed.into(),
                ..Default::default()
            })],
            &host.invocation(),
        );
        assert_eq!(last(&host)["state"], "stale");
        send(
            &mut plugin,
            &host,
            "page",
            json!({"op":"open", "location":location(25)}),
        );
        assert!(host.opened_locations().is_empty());
        assert_eq!(last(&host)["state"], "error");
    }
}

#[test]
fn source_hashes_cover_unreferenced_files_and_reject_changes_during_analysis() {
    let (host, mut plugin) = configured();
    host.add_file("src/Unreferenced.kt", "changed");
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
    send(&mut plugin, &host, "page", json!({"op":"refresh"}));
    assert_eq!(last(&host)["state"], "error");
    assert!(plugin.snapshot("/project").is_none());
}

#[test]
fn project_windows_cannot_open_another_projects_snapshot() {
    let (host, mut plugin) = configured();
    send(&mut plugin, &host, "page", json!({"op":"refresh"}));
    host.set_project_root(Some("/other"));
    send(&mut plugin, &host, "other-page", json!({"op":"ready"}));
    assert_eq!(last(&host)["clientId"], "other-page");
    send(
        &mut plugin,
        &host,
        "page",
        json!({"op":"open", "location":location(12)}),
    );
    assert!(host.opened_locations().is_empty());
    assert_eq!(last(&host)["state"], "error");
    host.set_project_root(Some("/project"));
    send(&mut plugin, &host, "reopened", json!({"op":"ready"}));
    assert_eq!(last(&host)["clientId"], "reopened");
    assert_eq!(last(&host)["op"], "graph");
}

#[test]
fn invalid_analyzer_locations_are_rejected_including_diagnostics_and_sites() {
    assert!(Graph::parse(&output()).is_ok());
    for path in ["../bad.kt", "/bad.java", "src/../bad.java", r"src\bad.java"] {
        let mut data: Value = serde_json::from_str(&output()).unwrap();
        data["edges"][0]["sites"][0]["location"]["path"] = json!(path);
        assert!(Graph::parse(&data.to_string()).is_err());
    }
    let mut data: Value = serde_json::from_str(&output()).unwrap();
    data["diagnostics"] = json!([{"message":"error", "location":{"path":"missing.kt", "offset":0, "line":1, "column":1}}]);
    assert!(Graph::parse(&data.to_string()).is_err());
}

#[test]
fn unsaved_sources_prevent_command_analysis() {
    let (host, mut plugin) = configured();
    host.type_in_editor(" // pending");
    assert!(
        plugin
            .run_command("show", &host.invocation(), None)
            .is_err()
    );
    assert!(host.process_runs().is_empty());
}
