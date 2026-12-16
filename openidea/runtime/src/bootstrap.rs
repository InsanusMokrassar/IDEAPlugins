use openidea_plugin::{Error, host};

pub const MAX_ARCHIVE_BYTES: usize = 160 << 20;
const MAX_CLASS_BYTES: usize = 16 << 20;
const CHUNK_BYTES: usize = 4 << 20;
pub(crate) const RETRY_EXIT: i32 = 86;
pub(crate) const RETRY_PREFIX: &str = "OPENIDEA_BUNDLE_RETRY:";

/// Build-generated, immutable analyzer payload. No archive-sized heap copy is made in Wasm.
#[derive(Clone, Copy)]
pub struct Bundle {
    pub archive: &'static [u8],
    pub sha256: &'static str,
    pub bootstrap_class: &'static [u8],
}

impl Bundle {
    pub(crate) fn prepare(
        self,
        main: &str,
        arguments: &[String],
        task: &host::Task,
        force: bool,
    ) -> Result<Vec<String>, Error> {
        if self.archive.is_empty() || self.archive.len() > MAX_ARCHIVE_BYTES {
            return Err(Error::Invalid(
                "Bundled analyzer must be between 1 byte and 160 MiB.".into(),
            ));
        }
        if self.sha256.len() != 64
            || !self
                .sha256
                .bytes()
                .all(|c| c.is_ascii_digit() || matches!(c, b'a'..=b'f'))
            || self.bootstrap_class.len() > MAX_CLASS_BYTES
            || !self.bootstrap_class.starts_with(&[0xca, 0xfe, 0xba, 0xbe])
        {
            return Err(Error::Invalid(
                "The plugin contains an invalid analyzer bundle. Reinstall this plugin.".into(),
            ));
        }
        let directory = host::fs::plugin_dir()?;
        if !super::valid_classpath_directory(&directory) {
            return Err(Error::Invalid(
                "OpenIDEA's private plugin directory cannot be used as a Java classpath.".into(),
            ));
        }
        let directory = directory.trim_end_matches(['/', '\\']);
        let cache = format!("{directory}/analyzer-{}", self.sha256);
        let count = self.archive.len().div_ceil(CHUNK_BYTES);
        let ready =
            host::fs::read_file(&format!("{cache}/.ready")).is_ok_and(|value| value == self.sha256);
        // Always restore our small executable entry point; cached jar contents are checked by Java.
        host::fs::write_bytes(
            &format!("{directory}/OpenIdeaAnalyzerBootstrap.class"),
            self.bootstrap_class,
        )?;
        if force || !ready {
            for (index, part) in self.archive.chunks(CHUNK_BYTES).enumerate() {
                if task.is_cancelled() {
                    return Err(Error::Cancelled);
                }
                task.report(
                    index as u32,
                    Some(count as u32),
                    Some("Preparing bundled analyzer"),
                );
                host::fs::write_bytes(&format!("{cache}.part-{index:04}"), part)?;
            }
            task.report(
                count as u32,
                Some(count as u32),
                Some("Verifying bundled analyzer"),
            );
        }
        let mut args = vec![
            "-Dfile.encoding=UTF-8".into(),
            "-cp".into(),
            directory.into(),
            "OpenIdeaAnalyzerBootstrap".into(),
            cache,
            self.sha256.into(),
            count.to_string(),
            main.into(),
        ];
        args.extend_from_slice(arguments);
        Ok(args)
    }
}
