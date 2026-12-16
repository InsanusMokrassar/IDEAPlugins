use idea_plugins_openidea_runtime::{Analyzer, Bundle, Runtime, SnapshotData, SourceLocation};
use openidea_plugin::mock::MockHost;
use openidea_plugin::{Error, Invocation, ProcessOutput, host};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::cell::Cell;
use std::collections::BTreeMap;
use std::rc::Rc;

const HASH: &str = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
const CLASS: &[u8] = &[0xca, 0xfe, 0xba, 0xbe, 0, 0, 0, 61];
static ARCHIVE: [u8; (4 << 20) + 3] = [7; (4 << 20) + 3];

#[derive(Serialize, Deserialize)]
struct Data {
    #[serde(default, skip_serializing)]
    hashes: BTreeMap<String, String>,
}

impl SnapshotData for Data {
    fn locations(&self) -> Vec<&SourceLocation> {
        vec![]
    }
    fn source_hashes(&self) -> &BTreeMap<String, String> {
        &self.hashes
    }
}

struct Bundled;

impl Analyzer for Bundled {
    type Data = Data;
    const VIEW: &'static str = "test";
    const TITLE: &'static str = "Bundled test";
    const MAIN_CLASS: &'static str = "test.Main";
    const JAVA_VERSION: &'static str = "17";
    const SOURCE_LABEL: &'static str = "Kotlin";
    const SOURCE_EXTENSIONS: &'static [&'static str] = &["kt"];
    fn bundle() -> Option<Bundle> {
        Some(Bundle {
            archive: &ARCHIVE,
            sha256: HASH,
            bootstrap_class: CLASS,
        })
    }
    fn arguments(_ctx: &Invocation, root: &str, _options: &Value) -> Result<Vec<String>, Error> {
        Ok(vec![
            "--format".into(),
            "json".into(),
            "--".into(),
            root.into(),
        ])
    }
}

fn configured() -> MockHost {
    let host =
        MockHost::install().with_capabilities(&["project.read", "editor.read", "process:java"]);
    host.on_process("java", |_, _| {
        Ok(ProcessOutput {
            status: Some(0),
            stdout: "{}".into(),
            stderr: String::new(),
        })
    });
    host
}

#[test]
fn bundled_refresh_needs_no_directory_and_stages_bounded_private_parts() {
    let host = configured();
    let mut runtime = Runtime::<Bundled>::default();
    runtime.refresh(&host.invocation(), &Value::Null).unwrap();
    let directory = host::fs::plugin_dir().unwrap();
    let cache = format!("{directory}/analyzer-{HASH}");
    assert_eq!(
        host::fs::read_bytes(&format!("{cache}.part-0000"))
            .unwrap()
            .len(),
        4 << 20
    );
    assert_eq!(
        host::fs::read_bytes(&format!("{cache}.part-0001")).unwrap(),
        [7, 7, 7]
    );
    assert_eq!(
        host::fs::read_bytes(&format!("{directory}/OpenIdeaAnalyzerBootstrap.class")).unwrap(),
        CLASS
    );
    let runs = host.process_runs();
    assert_eq!(runs.len(), 1);
    assert_eq!(runs[0].program, "java");
    assert_eq!(runs[0].cwd.as_deref(), Some("/project"));
    assert_eq!(
        runs[0].args,
        [
            "-Dfile.encoding=UTF-8",
            "-cp",
            &directory,
            "OpenIdeaAnalyzerBootstrap",
            &cache,
            HASH,
            "2",
            "test.Main",
            "--format",
            "json",
            "--",
            "/project"
        ]
    );
    assert!(!runtime.snapshot("/project").unwrap().stale);
}

#[test]
fn ready_cache_avoids_recopy_and_corrupt_parts_are_repaired_once() {
    let host = configured();
    let directory = host::fs::plugin_dir().unwrap();
    let cache = format!("{directory}/analyzer-{HASH}");
    host.add_external_file(&format!("{cache}/.ready"), HASH);
    host::fs::write_bytes(&format!("{cache}.part-0000"), b"corrupt").unwrap();
    let mut runtime = Runtime::<Bundled>::default();
    runtime.refresh(&host.invocation(), &Value::Null).unwrap();
    assert_eq!(
        host::fs::read_bytes(&format!("{cache}.part-0000")).unwrap(),
        b"corrupt"
    );
    let count = Rc::new(Cell::new(0));
    host.on_process("java", move |_, _| {
        count.set(count.get() + 1);
        Ok(if count.get() == 1 {
            ProcessOutput {
                status: Some(86),
                stdout: String::new(),
                stderr:
                    "Picked up JAVA_TOOL_OPTIONS: -Dexample=true\nOPENIDEA_BUNDLE_RETRY: corrupt"
                        .into(),
            }
        } else {
            ProcessOutput {
                status: Some(0),
                stdout: "{}".into(),
                stderr: String::new(),
            }
        })
    });
    runtime.refresh(&host.invocation(), &Value::Null).unwrap();
    assert_eq!(host.process_runs().len(), 3);
    assert_eq!(
        host::fs::read_bytes(&format!("{cache}.part-0000"))
            .unwrap()
            .len(),
        4 << 20
    );
    assert!(!runtime.snapshot("/project").unwrap().stale);
}

#[test]
fn failed_repair_is_not_retried_forever_and_keeps_the_snapshot_stale() {
    let host = configured();
    let mut runtime = Runtime::<Bundled>::default();
    runtime.refresh(&host.invocation(), &Value::Null).unwrap();
    host.on_process("java", |_, _| {
        Ok(ProcessOutput {
            status: Some(86),
            stdout: String::new(),
            stderr: "OPENIDEA_BUNDLE_RETRY: corrupt".into(),
        })
    });
    assert!(runtime.refresh(&host.invocation(), &Value::Null).is_err());
    assert_eq!(host.process_runs().len(), 3);
    assert!(runtime.snapshot("/project").unwrap().stale);
}

#[test]
fn old_java_failure_names_the_required_runtime_without_directory_setup() {
    let host = configured();
    host.on_process("java", |_, _| {
        Ok(ProcessOutput {
            status: Some(1),
            stdout: String::new(),
            stderr: "UnsupportedClassVersionError".into(),
        })
    });
    let error = Runtime::<Bundled>::default()
        .refresh(&host.invocation(), &Value::Null)
        .unwrap_err()
        .to_string();
    assert!(error.contains("requires Java 17+"), "{error}");
    assert!(!error.contains("Analyzer directory"), "{error}");
}
