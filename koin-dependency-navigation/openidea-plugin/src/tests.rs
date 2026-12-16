use super::*;
use openidea_plugin::mock::MockHost;
use openidea_plugin::{DocumentChanged, ProcessOutput};
use openidea_runtime::SnapshotData;

const PATH: &str = "src/Koin.kt";
const SOURCE: &str = "single { Service() }\nget<Service>()\ngetAll<Service>()\n";

fn location(operation: &str) -> Value {
    let offset = SOURCE.find(operation).unwrap();
    json!({"path": PATH, "offset": offset, "line": SOURCE[..offset].bytes().filter(|byte| *byte == b'\n').count() + 1, "column": 1})
}

fn site_id(operation: &str) -> String {
    format!("{PATH}:{}", SOURCE.find(operation).unwrap())
}

fn output() -> Value {
    let definition = site_id("single");
    let lookup = site_id("get<");
    let all = site_id("getAll");
    json!({
        "sites": [
            {"id": definition, "kind": "DEFINITION", "types": ["sample.Service"], "displayType": "Service", "qualifier": {"kind": "NONE", "value": null}, "operation": "single", "label": "single · Service", "location": location("single"), "targets": [lookup, all]},
            {"id": lookup, "kind": "LOOKUP", "types": ["sample.Service"], "displayType": "Service", "qualifier": {"kind": "NONE", "value": null}, "operation": "get", "label": "get · Service", "location": location("get<"), "targets": [definition]},
            {"id": all, "kind": "LOOKUP", "types": ["sample.Service"], "displayType": "Service", "qualifier": {"kind": "ANY", "value": null}, "operation": "getAll", "label": "getAll · Service", "location": location("getAll"), "targets": [definition]}
        ],
        "diagnostics": [], "sourceHashes": {PATH: fingerprint(SOURCE)}
    })
}

fn configured() -> (MockHost, KoinDependencyNavigation) {
    let host = MockHost::install().with_capabilities(&[
        "project.read",
        "editor.read",
        "process:java",
        "events",
    ]);
    // Native tests exercise the runtime without embedding the release's analyzer archive.
    host.set_setting("analyzerDirectory", r#""/test/analyzer""#);
    host.add_file(PATH, SOURCE);
    host.on_process("java", |_, _| {
        Ok(ProcessOutput {
            status: Some(0),
            stdout: output().to_string(),
            stderr: String::new(),
        })
    });
    let mut plugin = KoinDependencyNavigation::default();
    plugin
        .activate(&host.context("dev.inmo.openidea.koin.dependency.navigation"))
        .unwrap();
    send(&mut plugin, &host, "page", json!({"op": "ready"}));
    (host, plugin)
}

fn send(plugin: &mut KoinDependencyNavigation, host: &MockHost, client: &str, mut message: Value) {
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

fn document(text: &str) -> Document {
    Document {
        path: format!("/project/{PATH}"),
        language: "kotlin".into(),
        version: 1,
        text: text.into(),
    }
}

#[test]
fn refresh_passes_semantic_mode_and_settings_without_shell_interpolation() {
    let (host, mut plugin) = configured();
    host.set_setting("includeTests", "true");
    host.set_setting("modelPath", r#"".openidea/custom model.json""#);
    send(&mut plugin, &host, "page", json!({"op": "refresh"}));
    let runs = host.process_runs();
    assert_eq!(runs.len(), 1);
    assert_eq!(runs[0].program, "java");
    assert_eq!(
        &runs[0].args[runs[0].args.iter().position(|arg| arg == MAIN).unwrap() + 1..],
        [
            "koin",
            "--format",
            "json",
            "--source-hashes",
            "--include-tests",
            "--model",
            ".openidea/custom model.json",
            "--",
            "/project"
        ]
    );
    let message = last_message(&host);
    assert_eq!(message["op"], "graph");
    assert_eq!(message["clientId"], "page");
    assert_eq!(
        message["graph"]["sites"][0]["targets"],
        output()["sites"][0]["targets"]
    );
    assert!(message["graph"].get("sourceHashes").is_none());
    send(
        &mut plugin,
        &host,
        "page",
        json!({"op": "open", "location": location("get<")}),
    );
    assert_eq!(
        host.opened_locations(),
        [(format!("/project/{PATH}"), 1, 0)]
    );
}

#[test]
fn invalid_model_setting_is_rejected_before_launch() {
    let (host, mut plugin) = configured();
    for path in ["../outside.json", "/absolute.json", "C:/outside.json"] {
        host.set_setting("modelPath", &json!(path).to_string());
        send(&mut plugin, &host, "page", json!({"op": "refresh"}));
        assert_eq!(last_message(&host)["state"], "error");
    }
    assert!(host.process_runs().is_empty());
}

#[test]
fn project_setup_stages_the_bundled_export_script_without_running_a_build() {
    let (host, mut plugin) = configured();
    send(&mut plugin, &host, "page", json!({"op": "setup"}));
    let message = last_message(&host);
    assert_eq!(message["op"], "setup");
    assert_eq!(message["clientId"], "page");
    assert!(
        message["scriptPath"]
            .as_str()
            .unwrap()
            .ends_with("export-model.gradle")
    );
    assert!(
        message["command"]
            .as_str()
            .unwrap()
            .contains("exportOpenIdeaAnalysis")
    );
    assert!(host.process_runs().is_empty());
}

#[test]
fn caret_navigation_uses_cached_targets_and_picker() {
    let (host, mut plugin) = configured();
    send(&mut plugin, &host, "page", json!({"op": "refresh"}));
    host.open_editor(
        &format!("/project/{PATH}"),
        "kotlin",
        SOURCE,
        &[(0, 2, 0, 2)],
    );
    let id = site_id("getAll");
    host.answer_next_prompt(Some(&[&id]));
    plugin
        .run_command("navigate", &host.invocation(), None)
        .unwrap();
    assert_eq!(
        host.opened_locations(),
        [(format!("/project/{PATH}"), 2, 0)]
    );
    assert_eq!(host.process_runs().len(), 1);
    host.open_editor(
        &format!("/project/{PATH}"),
        "kotlin",
        SOURCE,
        &[(1, 10, 1, 10)],
    );
    plugin
        .run_command("navigate", &host.invocation(), None)
        .unwrap();
    assert_eq!(
        host.opened_locations().last(),
        Some(&(format!("/project/{PATH}"), 0, 0))
    );
}

#[test]
fn gutters_never_launch_analysis_and_discard_changed_documents() {
    let (host, mut plugin) = configured();
    assert!(plugin.gutter_actions(&document(SOURCE)).is_empty());
    assert!(host.process_runs().is_empty());
    send(&mut plugin, &host, "page", json!({"op": "refresh"}));
    let actions = plugin.gutter_actions(&document(SOURCE));
    assert_eq!(actions.len(), 3);
    assert_eq!(actions[1].line, 1);
    assert_eq!(actions[1].command, "navigate");
    plugin
        .run_command(
            "navigate",
            &host.invocation(),
            actions[1].argument.as_deref(),
        )
        .unwrap();
    assert_eq!(
        host.opened_locations(),
        [(format!("/project/{PATH}"), 0, 0)]
    );
    assert!(
        plugin
            .gutter_actions(&document(&format!("// edited\n{SOURCE}")))
            .is_empty()
    );
    assert_eq!(host.process_runs().len(), 1);
    plugin.handle_events(
        &[Event::DocumentChanged(DocumentChanged {
            path: "/project/src/Service.java".into(),
            ..Default::default()
        })],
        &host.invocation(),
    );
    assert!(plugin.gutter_actions(&document(SOURCE)).is_empty());
    assert!(
        plugin
            .run_command(
                "navigate",
                &host.invocation(),
                actions[1].argument.as_deref()
            )
            .unwrap_err()
            .to_string()
            .contains("Refresh")
    );
}

#[test]
fn caret_and_gutter_reject_unsaved_origin_without_a_delivered_change_event() {
    let (host, mut plugin) = configured();
    send(&mut plugin, &host, "page", json!({"op": "refresh"}));
    let actions = plugin.gutter_actions(&document(SOURCE));
    host.add_file(PATH, &format!("// changed\n{SOURCE}"));
    assert!(
        plugin
            .run_command(
                "navigate",
                &host.invocation(),
                actions[1].argument.as_deref()
            )
            .is_err()
    );
    assert!(host.opened_locations().is_empty());
    assert!(plugin.runtime.snapshot("/project").unwrap().stale);
}

#[test]
fn clients_and_gutter_arguments_cannot_cross_projects() {
    let (host, mut plugin) = configured();
    send(&mut plugin, &host, "page", json!({"op": "refresh"}));
    let actions = plugin.gutter_actions(&document(SOURCE));
    send(
        &mut plugin,
        &host,
        "unknown",
        json!({"op": "open", "location": location("single")}),
    );
    assert_eq!(last_message(&host)["state"], "error");
    host.set_project_root(Some("/other"));
    send(&mut plugin, &host, "other-page", json!({"op": "ready"}));
    send(&mut plugin, &host, "other-page", json!({"op": "refresh"}));
    assert_eq!(last_message(&host)["clientId"], "other-page");
    assert_eq!(last_message(&host)["project"], "/other");
    let failure = plugin
        .run_command(
            "navigate",
            &host.invocation(),
            actions[1].argument.as_deref(),
        )
        .unwrap_err();
    assert!(failure.to_string().contains("another project"));
    assert!(host.opened_locations().is_empty());
}

#[test]
fn corrupt_target_ids_and_untrusted_paths_are_rejected() {
    let mut raw = output();
    raw["sites"][0]["targets"] = json!(["unknown"]);
    assert!(Index::parse(&raw.to_string()).is_err());
    raw = output();
    raw["sites"][0]["targets"] = json!([site_id("single")]);
    assert!(Index::parse(&raw.to_string()).is_err());
    raw = output();
    raw["sites"][0]["id"] = json!(site_id("get<"));
    assert!(Index::parse(&raw.to_string()).is_err());
    raw = output();
    raw["sourceHashes"] = json!({"../escape.kt": fingerprint(SOURCE)});
    assert!(Index::parse(&raw.to_string()).is_err());
}

#[test]
fn missing_or_unmatched_semantic_sites_do_not_trigger_name_guesses() {
    let (host, mut plugin) = configured();
    host.open_editor(
        &format!("/project/{PATH}"),
        "kotlin",
        SOURCE,
        &[(1, 0, 1, 0)],
    );
    assert!(
        plugin
            .run_command("navigate", &host.invocation(), None)
            .unwrap_err()
            .to_string()
            .contains("Refresh")
    );
    assert!(host.process_runs().is_empty());
    host.on_process("java", |_, _| {
        let mut raw = output();
        for site in raw["sites"].as_array_mut().unwrap() {
            site["targets"] = json!([]);
        }
        Ok(ProcessOutput {
            status: Some(0),
            stdout: raw.to_string(),
            stderr: String::new(),
        })
    });
    send(&mut plugin, &host, "page", json!({"op": "refresh"}));
    assert!(plugin.gutter_actions(&document(SOURCE)).is_empty());
    assert!(
        plugin
            .run_command("navigate", &host.invocation(), None)
            .unwrap_err()
            .to_string()
            .contains("No matching definitions")
    );
    assert!(host.opened_locations().is_empty());
}

#[test]
fn host_relative_paths_handle_windows_without_accepting_sibling_projects() {
    assert_eq!(
        relative_path("C:/Work/App", r"\\?\C:\Work\App\src\A.kt"),
        Some("src/A.kt".into())
    );
    assert_eq!(relative_path("/", "/src/A.kt"), Some("src/A.kt".into()));
    assert!(relative_path("/project", "/project-other/A.kt").is_none());
    assert!(relative_path("/project", "/project/../other/A.kt").is_none());
}
