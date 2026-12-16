mod graph;

use graph::Graph;
use openidea_plugin::{Error, Invocation, register_plugin};
use openidea_runtime::{Analyzer, Runtime, setting};
use serde_json::Value;

const VIEW: &str = "navigation";
const MAIN: &str = "dev.inmo.idea.navigation.flow.diagram.cli.MainKt";

include!(concat!(env!("OUT_DIR"), "/bundled_analyzer.rs"));

pub struct Navigation;

impl Analyzer for Navigation {
    type Data = Graph;

    const VIEW: &'static str = VIEW;
    const TITLE: &'static str = "Navigation Flow Diagram";
    const MAIN_CLASS: &'static str = MAIN;
    const JAVA_VERSION: &'static str = "17";
    const SOURCE_LABEL: &'static str = "Kotlin";
    const SOURCE_EXTENSIONS: &'static [&'static str] = &["kt", "kts"];
    const TASK_TITLE: &'static str = "Analyzing dev.inmo.navigation";

    fn bundle() -> Option<openidea_runtime::Bundle> {
        bundled_analyzer()
    }

    fn arguments(_ctx: &Invocation, root: &str, _options: &Value) -> Result<Vec<String>, Error> {
        let mut args = vec!["--format".into(), "json".into(), "--source-hashes".into()];
        if setting("includeTests").unwrap_or(false) {
            args.push("--include-tests".into());
        }
        args.extend(["--".into(), root.into()]);
        Ok(args)
    }
}

pub type NavigationFlowDiagram = Runtime<Navigation>;

register_plugin!(NavigationFlowDiagram, views);

#[cfg(test)]
mod tests;
