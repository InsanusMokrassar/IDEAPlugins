mod graph;

use graph::Graph;
use openidea_plugin::{Error, Invocation, host, register_plugin};
use openidea_runtime::{Analyzer, Bundle, Runtime, setting, valid_path};
use serde_json::{Value, json};

include!(concat!(env!("OUT_DIR"), "/bundled_analyzer.rs"));

const VIEW: &str = "calls";
const MAIN: &str = "dev.inmo.openidea.cli.MainKt";

pub struct Calls;

impl Analyzer for Calls {
    type Data = Graph;
    const VIEW: &'static str = VIEW;
    const TITLE: &'static str = "Function Call Graph";
    const MAIN_CLASS: &'static str = MAIN;
    const JAVA_VERSION: &'static str = "17";
    const SOURCE_LABEL: &'static str = "Java and Kotlin";
    const SOURCE_EXTENSIONS: &'static [&'static str] = &["kt", "java"];
    const TASK_TITLE: &'static str = "Resolving Java and Kotlin calls";
    const PROJECT_MODEL: bool = true;

    fn bundle() -> Option<Bundle> {
        bundled_analyzer()
    }

    fn arguments(ctx: &Invocation, root: &str, options: &Value) -> Result<Vec<String>, Error> {
        let point = if options.get("file").is_some() {
            let file = options["file"]
                .as_str()
                .ok_or_else(|| Error::Invalid("Invalid source file.".into()))?;
            Selection {
                file: file.into(),
                line: positive(options, "line")?,
                column: positive(options, "column")?,
            }
        } else {
            if options.get("line").is_some() || options.get("column").is_some() {
                return Err(Error::Invalid("A source position needs a file.".into()));
            }
            let editor = ctx.editor().ok_or_else(|| {
                Error::Invalid("Place the caret on a Java or Kotlin function first.".into())
            })?;
            let selection = editor.selections()?.first().copied().unwrap_or_default();
            Selection {
                file: relative_source(root, &editor.path())?,
                line: selection
                    .start
                    .line
                    .checked_add(1)
                    .ok_or_else(|| Error::Invalid("Invalid caret line.".into()))?,
                column: selection
                    .start
                    .character
                    .checked_add(1)
                    .ok_or_else(|| Error::Invalid("Invalid caret column.".into()))?,
            }
        };
        if !valid_path(&point.file)
            || ![".java", ".kt"]
                .iter()
                .any(|extension| point.file.ends_with(extension))
        {
            return Err(Error::Invalid(
                "Select a Java or Kotlin source file inside this project.".into(),
            ));
        }
        let depth = if options.get("depth").is_some() {
            positive(options, "depth")?
        } else {
            2
        };
        if depth > 5 {
            return Err(Error::Invalid("Depth must be between 1 and 5.".into()));
        }
        let mut args = vec![
            "calls".into(),
            root.into(),
            "--file".into(),
            point.file,
            "--line".into(),
            point.line.to_string(),
            "--column".into(),
            point.column.to_string(),
            "--depth".into(),
            depth.to_string(),
            "--source-hashes".into(),
        ];
        if setting("includeTests").unwrap_or(false) {
            args.push("--include-tests".into());
        }
        let model: String = setting("modelPath").unwrap_or_default();
        // An omitted model preserves the CLI's fallback for simple source-only projects.
        if !model.trim().is_empty() {
            if !valid_path(model.trim()) {
                return Err(Error::Invalid(
                    "Model path must be relative to the project.".into(),
                ));
            }
            args.extend(["--model".into(), model.trim().into()]);
        }
        Ok(args)
    }

    fn command(
        runtime: &mut Runtime<Self>,
        id: &str,
        ctx: &Invocation,
        _arg: Option<&str>,
    ) -> Option<Result<Option<String>, Error>> {
        if id != "show" {
            return None;
        }
        Some((|| {
            host::reveal_view(VIEW)?;
            runtime.refresh(ctx, &json!({"depth": 2}))?;
            Ok(None)
        })())
    }
}

struct Selection {
    file: String,
    line: u32,
    column: u32,
}

fn positive(options: &Value, key: &str) -> Result<u32, Error> {
    options[key]
        .as_u64()
        .and_then(|value| u32::try_from(value).ok())
        .filter(|value| *value > 0)
        .ok_or_else(|| Error::Invalid(format!("{key} must be a positive integer.")))
}

fn relative_source(root: &str, file: &str) -> Result<String, Error> {
    fn normalized(path: &str) -> String {
        let path = path.replace('\\', "/");
        path.strip_prefix("//?/UNC/")
            .map(|rest| format!("//{rest}"))
            .unwrap_or_else(|| path.strip_prefix("//?/").unwrap_or(&path).to_owned())
    }
    let root = normalized(root);
    let file = normalized(file);
    let prefix = format!("{}/", root.trim_end_matches('/'));
    let windows = root.as_bytes().get(1) == Some(&b':') || root.starts_with("//");
    let matches = file.get(..prefix.len()).is_some_and(|candidate| {
        if windows {
            candidate.eq_ignore_ascii_case(&prefix)
        } else {
            candidate == prefix
        }
    });
    if !matches {
        return Err(Error::Invalid(
            "The active editor is outside this project.".into(),
        ));
    }
    let relative = &file[prefix.len()..];
    if !valid_path(relative) {
        return Err(Error::Invalid("Invalid source path.".into()));
    }
    Ok(relative.into())
}

pub type FunctionCallGraph = Runtime<Calls>;
register_plugin!(FunctionCallGraph, views);

#[cfg(test)]
mod tests;
