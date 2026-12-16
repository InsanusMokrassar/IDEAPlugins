"""Check the aggregate ZIP without Gradle, network access or credentials."""

import io
import os
from pathlib import Path
import shutil
import stat
import tempfile
import unittest
from unittest.mock import patch
import warnings
import zipfile

from package_plugins import package_plugins


PLUGINS = {
    "koin-dependency-navigation-1.0.4.zip": "dev.inmo.idea.koin.dependency.navigation",
    "navigation-flow-diagram-0.1.2.zip": "dev.inmo.idea.navigation.flow.diagram",
    "function-call-graph-0.1.2.zip": "dev.inmo.idea.function.call.graph",
}
OPENIDEA_PLUGINS = {
    "koin-dependency-navigation-openidea-1.0.4.oiplugin": "dev.inmo.openidea.koin.dependency.navigation",
    "navigation-flow-diagram-openidea-0.1.2.oiplugin": "dev.inmo.openidea.navigation.flow.diagram",
    "function-call-graph-openidea-0.1.2.oiplugin": "dev.inmo.openidea.function.call.graph",
}


def plugin_zip(plugin_id):
    jar_bytes = io.BytesIO()
    with zipfile.ZipFile(jar_bytes, "w") as jar:
        jar.writestr("META-INF/plugin.xml", f"<idea-plugin><id>{plugin_id}</id></idea-plugin>")
    plugin_bytes = io.BytesIO()
    with zipfile.ZipFile(plugin_bytes, "w") as plugin:
        plugin.writestr("plugin/lib/plugin.jar", jar_bytes.getvalue())
    return plugin_bytes.getvalue()


def openidea_zip(plugin_id, manifest=None):
    plugin_bytes = io.BytesIO()
    with zipfile.ZipFile(plugin_bytes, "w") as plugin:
        plugin.writestr("plugin.toml", manifest if manifest is not None else f'id = "{plugin_id}"\n')
        plugin.writestr("dist/plugin.wasm", b"\0asmopaque bundled runtime")
    return plugin_bytes.getvalue()


class PackagePluginsTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        (self.root / "gradle.properties").write_text("bundleVersion=1.0.0\n", encoding="utf-8")
        self.inputs = self.root / "local.dists"
        self.inputs.mkdir()
        self.openidea_inputs = self.root / "local.openidea"
        self.openidea_inputs.mkdir()
        self.originals = {f"intellij/{name}": plugin_zip(plugin_id) for name, plugin_id in PLUGINS.items()}
        self.originals.update({f"openidea/{name}": openidea_zip(plugin_id) for name, plugin_id in OPENIDEA_PLUGINS.items()})
        for name, content in self.originals.items():
            self.input_path(name).write_bytes(content)

    def input_path(self, name):
        platform, filename = name.split("/", 1)
        return (self.inputs if platform == "intellij" else self.openidea_inputs) / filename

    def test_repo_named_archive_contains_exactly_six_unchanged_platform_packages(self):
        (self.inputs / "local.notes.txt").write_text("Do not publish me", encoding="utf-8")
        (self.openidea_inputs / "local.notes.txt").write_text("Do not publish me either", encoding="utf-8")
        metadata = package_plugins(self.root, "InsanusMokrassar/IDEAPlugins")
        self.assertEqual({
            "version": "1.0.0", "tag": "IDEAPlugins-v1.0.0",
            "zip": "build/distributions/IDEAPlugins-1.0.0.zip",
            "name": "IDEAPlugins-1.0.0.zip",
        }, metadata)
        with zipfile.ZipFile(self.root / metadata["zip"]) as bundle:
            self.assertEqual(sorted(self.originals), bundle.namelist())
            self.assertEqual(self.originals, {name: bundle.read(name) for name in bundle.namelist()})
            for entry in bundle.infolist():
                self.assertEqual((1980, 1, 1, 0, 0, 0), entry.date_time)
                self.assertEqual(3, entry.create_system)
                self.assertEqual(0o100644, entry.external_attr >> 16)
                self.assertEqual(zipfile.ZIP_STORED, entry.compress_type)

    def test_retry_is_identical_after_input_order_mtime_and_permissions_change(self):
        metadata = package_plugins(self.root, "owner/IDEAPlugins")
        output = self.root / metadata["zip"]
        original = output.read_bytes()
        for name in self.originals:
            self.input_path(name).unlink()
        for name, content in reversed(list(self.originals.items())):
            path = self.input_path(name)
            path.write_bytes(content)
            os.utime(path, (1_700_000_000, 1_700_000_000))
            path.chmod(0o600)
        package_plugins(self.root, "owner/IDEAPlugins")
        self.assertEqual(original, output.read_bytes())

    def test_repository_rename_changes_archive_and_tag(self):
        metadata = package_plugins(self.root, "another-owner/RenamedPlugins")
        self.assertEqual("RenamedPlugins-v1.0.0", metadata["tag"])
        self.assertEqual("build/distributions/RenamedPlugins-1.0.0.zip", metadata["zip"])
        self.assertEqual(Path(metadata["zip"]).name, metadata["name"])

    def test_missing_plugin_is_rejected_before_creating_bundle(self):
        (self.inputs / next(iter(PLUGINS))).unlink()
        with self.assertRaisesRegex(ValueError, "Expected exactly three plugin ZIPs"):
            package_plugins(self.root, "owner/IDEAPlugins")
        self.assertFalse((self.root / "build").exists())

    def test_extra_cli_or_stale_zip_is_rejected(self):
        (self.inputs / "cli.zip").write_bytes(b"Not an installable plugin")
        with self.assertRaisesRegex(ValueError, "Expected exactly three plugin ZIPs"):
            package_plugins(self.root, "owner/IDEAPlugins")

    def test_missing_openidea_package_is_rejected_before_creating_bundle(self):
        (self.openidea_inputs / next(iter(OPENIDEA_PLUGINS))).unlink()
        with self.assertRaisesRegex(ValueError, "Expected exactly three OpenIDEA packages"):
            package_plugins(self.root, "owner/IDEAPlugins")
        self.assertFalse((self.root / "build").exists())

    def test_missing_openidea_directory_is_rejected(self):
        shutil.rmtree(self.openidea_inputs)
        with self.assertRaisesRegex(ValueError, "Expected exactly three OpenIDEA packages"):
            package_plugins(self.root, "owner/IDEAPlugins")
        self.assertFalse((self.root / "build").exists())

    def test_extra_stale_openidea_package_is_rejected(self):
        (self.openidea_inputs / "stale-0.0.1.oiplugin").write_bytes(openidea_zip(next(iter(OPENIDEA_PLUGINS.values()))))
        with self.assertRaisesRegex(ValueError, "Expected exactly three OpenIDEA packages"):
            package_plugins(self.root, "owner/IDEAPlugins")

    def test_duplicate_or_unknown_plugin_id_is_rejected(self):
        for directory, plugins, make_zip in [
            (self.inputs, PLUGINS, plugin_zip), (self.openidea_inputs, OPENIDEA_PLUGINS, openidea_zip),
        ]:
            path = directory / next(iter(plugins))
            original = path.read_bytes()
            for plugin_id in [list(plugins.values())[-1], "unexpected.plugin"]:
                with self.subTest(platform=directory.name, plugin_id=plugin_id):
                    path.write_bytes(make_zip(plugin_id))
                    with self.assertRaisesRegex(ValueError, f"Expected one package for each plugin in {directory.name}"):
                        package_plugins(self.root, "owner/IDEAPlugins")
                path.write_bytes(original)

    def test_missing_descriptor_is_rejected(self):
        name = next(iter(PLUGINS))
        with zipfile.ZipFile(self.inputs / name, "w") as archive:
            archive.writestr("README.txt", "not a plugin")
        with self.assertRaisesRegex(ValueError, "Expected one plugin descriptor"):
            package_plugins(self.root, "owner/IDEAPlugins")

    def test_symlink_input_is_rejected(self):
        for directory, plugins in [(self.inputs, PLUGINS), (self.openidea_inputs, OPENIDEA_PLUGINS)]:
            path = directory / next(iter(plugins))
            external = self.root / path.name
            with self.subTest(platform=directory.name):
                path.rename(external)
                path.symlink_to(external)
                with self.assertRaisesRegex(ValueError, "regular file"):
                    package_plugins(self.root, "owner/IDEAPlugins")
            path.unlink()
            external.rename(path)

    def test_symlink_input_directory_is_rejected(self):
        external = self.root / "external"
        self.openidea_inputs.rename(external)
        self.openidea_inputs.symlink_to(external, target_is_directory=True)
        with self.assertRaisesRegex(ValueError, "directory must not be a symlink"):
            package_plugins(self.root, "owner/IDEAPlugins")

    def test_openidea_manifest_must_be_at_package_root(self):
        path = self.openidea_inputs / next(iter(OPENIDEA_PLUGINS))
        with zipfile.ZipFile(path, "w") as archive:
            archive.writestr("nested/plugin.toml", f'id = "{next(iter(OPENIDEA_PLUGINS.values()))}"\n')
        with self.assertRaisesRegex(ValueError, "Expected one root plugin.toml"):
            package_plugins(self.root, "owner/IDEAPlugins")

    def test_malformed_or_invalid_openidea_manifest_preserves_previous_bundle(self):
        metadata = package_plugins(self.root, "owner/IDEAPlugins")
        output = self.root / metadata["zip"]
        original = output.read_bytes()
        path = self.openidea_inputs / next(iter(OPENIDEA_PLUGINS))
        for manifest in ['id =', 'id = []', 'id = ""', 'name = "Missing ID"', b'\xff']:
            with self.subTest(manifest=manifest):
                path.write_bytes(openidea_zip("unused", manifest))
                with self.assertRaises(ValueError):
                    package_plugins(self.root, "owner/IDEAPlugins")
                self.assertEqual(original, output.read_bytes())
                self.assertEqual([output], list(output.parent.iterdir()))

    def test_duplicate_openidea_manifest_is_rejected(self):
        path = self.openidea_inputs / next(iter(OPENIDEA_PLUGINS))
        with warnings.catch_warnings():
            warnings.simplefilter("ignore", UserWarning)
            with zipfile.ZipFile(path, "a") as archive:
                archive.writestr("plugin.toml", 'id = "unexpected.plugin"\n')
        with self.assertRaisesRegex(ValueError, "Duplicate archive entry"):
            package_plugins(self.root, "owner/IDEAPlugins")

    def test_malformed_archives_are_rejected_before_creating_bundle(self):
        for directory, plugins in [(self.inputs, PLUGINS), (self.openidea_inputs, OPENIDEA_PLUGINS)]:
            path = directory / next(iter(plugins))
            original = path.read_bytes()
            with self.subTest(platform=directory.name):
                path.write_bytes(b"not a ZIP archive")
                with self.assertRaises(zipfile.BadZipFile):
                    package_plugins(self.root, "owner/IDEAPlugins")
                self.assertFalse((self.root / "build").exists())
            path.write_bytes(original)

    def test_unsafe_package_names_are_rejected(self):
        path = self.openidea_inputs / next(iter(OPENIDEA_PLUGINS))
        path.rename(self.openidea_inputs / "..\\escape.oiplugin")
        with self.assertRaisesRegex(ValueError, "Unsafe package filename"):
            package_plugins(self.root, "owner/IDEAPlugins")

    def test_archive_traversal_and_symlinks_are_rejected(self):
        for directory, plugins in [(self.inputs, PLUGINS), (self.openidea_inputs, OPENIDEA_PLUGINS)]:
            path = directory / next(iter(plugins))
            original = path.read_bytes()
            for name in ["../escape", "/absolute", "C:\\absolute", "safe/../escape"]:
                with self.subTest(platform=directory.name, entry=name):
                    with zipfile.ZipFile(path, "a") as archive:
                        archive.writestr(name, "unsafe")
                    with self.assertRaisesRegex(ValueError, "Unsafe archive entry"):
                        package_plugins(self.root, "owner/IDEAPlugins")
                path.write_bytes(original)
            with self.subTest(platform=directory.name, entry="symlink"):
                link = zipfile.ZipInfo("linked")
                link.create_system = 3
                link.external_attr = (stat.S_IFLNK | 0o777) << 16
                with zipfile.ZipFile(path, "a") as archive:
                    archive.writestr(link, "../outside")
                with self.assertRaisesRegex(ValueError, "must not be symlinks"):
                    package_plugins(self.root, "owner/IDEAPlugins")
            path.write_bytes(original)

    def test_identity_checks_never_read_wasm_or_load_whole_packages(self):
        archive_open = zipfile.ZipFile.open

        def guarded_open(archive, member, *args, **kwargs):
            name = member.filename if isinstance(member, zipfile.ZipInfo) else member
            self.assertNotEqual("dist/plugin.wasm", name, "Identity validation must not decompress the bundled Wasm")
            return archive_open(archive, member, *args, **kwargs)

        with patch.object(zipfile.ZipFile, "open", guarded_open), patch.object(
            Path, "read_bytes", side_effect=AssertionError("Whole packages must be streamed, not read into RAM"),
        ):
            metadata = package_plugins(self.root, "owner/IDEAPlugins")
        self.assertTrue((self.root / metadata["zip"]).is_file())

    def test_nul_in_original_archive_filename_is_rejected(self):
        path = self.openidea_inputs / next(iter(OPENIDEA_PLUGINS))
        with zipfile.ZipFile(path, "a") as archive:
            archive.writestr("nulXentry", "unsafe")
        # Keep header lengths valid while exercising ZipInfo's NUL truncation.
        path.write_bytes(path.read_bytes().replace(b"nulXentry", b"nul\0entry"))
        with self.assertRaisesRegex(ValueError, "Unsafe archive entry"):
            package_plugins(self.root, "owner/IDEAPlugins")

    def test_failed_streaming_copy_preserves_previous_bundle_and_cleans_temporary_file(self):
        metadata = package_plugins(self.root, "owner/IDEAPlugins")
        output = self.root / metadata["zip"]
        original = output.read_bytes()
        interrupted = self.openidea_inputs / sorted(OPENIDEA_PLUGINS)[0]
        copy = shutil.copyfileobj

        def fail_on_openidea(source, destination, length):
            if getattr(source, "name", None) == str(interrupted):
                destination.write(source.read(16))
                raise OSError("simulated output failure")
            return copy(source, destination, length)

        with patch("package_plugins.shutil.copyfileobj", side_effect=fail_on_openidea):
            with self.assertRaisesRegex(OSError, "simulated output failure"):
                package_plugins(self.root, "owner/IDEAPlugins")
        self.assertEqual(original, output.read_bytes())
        self.assertEqual([output], list(output.parent.iterdir()))

    def test_unsafe_repository_or_version_cannot_escape_output_directory(self):
        for repository in ["owner/../escape", "owner/..", "owner/repo\nzip=evil"]:
            with self.subTest(repository=repository), self.assertRaises(ValueError):
                package_plugins(self.root, repository)
        for properties in ["", "bundleVersion=../escape\n", "bundleVersion=1.0.0\nbundleVersion=2.0.0\n"]:
            (self.root / "gradle.properties").write_text(properties, encoding="utf-8")
            with self.subTest(properties=properties), self.assertRaises(ValueError):
                package_plugins(self.root, "owner/IDEAPlugins")
        self.assertFalse((self.root / "build").exists())


if __name__ == "__main__":
    unittest.main()
