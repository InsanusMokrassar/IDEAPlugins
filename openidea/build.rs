use std::{env, fs, path::PathBuf};

fn main() {
    for key in [
        "OPENIDEA_ANALYZER_ARCHIVE",
        "OPENIDEA_ANALYZER_SHA256",
        "OPENIDEA_BOOTSTRAP_CLASS",
    ] {
        println!("cargo:rerun-if-env-changed={key}");
    }
    let output = PathBuf::from(env::var_os("OUT_DIR").unwrap()).join("bundled_analyzer.rs");
    if env::var("CARGO_CFG_TARGET_FAMILY").as_deref() != Ok("wasm") {
        fs::write(
            output,
            "fn bundled_analyzer() -> Option<openidea_runtime::Bundle> { None }\n",
        )
        .unwrap();
        return;
    }
    let archive = required_file("OPENIDEA_ANALYZER_ARCHIVE");
    let bootstrap = required_file("OPENIDEA_BOOTSTRAP_CLASS");
    let hash = env::var("OPENIDEA_ANALYZER_SHA256")
        .expect("Build the plugin through Gradle: analyzer SHA-256 is missing");
    assert!(
        hash.len() == 64
            && hash
                .bytes()
                .all(|c| c.is_ascii_digit() || matches!(c, b'a'..=b'f')),
        "Invalid analyzer SHA-256"
    );
    assert!(
        fs::metadata(&archive).unwrap().len() <= 160 << 20,
        "Bundled analyzer exceeds the Wasm memory budget (160 MiB)"
    );
    fs::write(output, format!(
        "fn bundled_analyzer() -> Option<openidea_runtime::Bundle> {{ Some(openidea_runtime::Bundle {{ archive: include_bytes!({archive:?}), sha256: {hash:?}, bootstrap_class: include_bytes!({bootstrap:?}) }}) }}\n"
    )).unwrap();
}

fn required_file(key: &str) -> PathBuf {
    let path = PathBuf::from(
        env::var_os(key)
            .unwrap_or_else(|| panic!("Build the plugin through Gradle: {key} is missing")),
    )
    .canonicalize()
    .unwrap_or_else(|error| panic!("Cannot read {key}: {error}"));
    println!("cargo:rerun-if-changed={}", path.display());
    path
}
