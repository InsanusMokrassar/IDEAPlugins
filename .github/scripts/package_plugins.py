"""Wrap the IntelliJ and OpenIDEA packages in one reproducible release bundle."""

import os
from pathlib import Path
import re
import shutil
import stat
import tempfile
import tomllib
import xml.etree.ElementTree as ET
import zipfile


PLUGIN_IDS = {
    "dev.inmo.idea.koin.dependency.navigation",
    "dev.inmo.idea.navigation.flow.diagram",
    "dev.inmo.idea.function.call.graph",
}
OPENIDEA_PLUGIN_IDS = {
    "dev.inmo.openidea.koin.dependency.navigation",
    "dev.inmo.openidea.navigation.flow.diagram",
    "dev.inmo.openidea.function.call.graph",
}
COPY_BUFFER_SIZE = 1024 * 1024
MAX_MANIFEST_BYTES = 1024 * 1024


def archive_entries(archive):
    """Validate package paths from the ZIP index without reading its payloads."""
    entries = archive.infolist()
    seen = set()
    for entry in entries:
        # ZipInfo.filename truncates NULs; validate the original name before that normalization.
        name = entry.orig_filename.rstrip("/")
        if (
            not name or "\\" in name or ":" in name
            or any(part in {"", ".", ".."} for part in name.split("/"))
            or any(ord(char) < 32 for char in name)
        ):
            raise ValueError(f"Unsafe archive entry: {entry.orig_filename!r}")
        if name in seen:
            raise ValueError(f"Duplicate archive entry: {entry.filename}")
        seen.add(name)
        if stat.S_ISLNK(entry.external_attr >> 16):
            raise ValueError(f"Archive entries must not be symlinks: {entry.filename}")
    return entries


def read_manifest(archive, entry):
    if entry.file_size > MAX_MANIFEST_BYTES:
        raise ValueError(f"Manifest exceeds {MAX_MANIFEST_BYTES} bytes: {entry.filename}")
    with archive.open(entry) as source:
        content = source.read(MAX_MANIFEST_BYTES + 1)
    if len(content) > MAX_MANIFEST_BYTES:
        raise ValueError(f"Manifest exceeds {MAX_MANIFEST_BYTES} bytes: {entry.filename}")
    return content


def plugin_id(path):
    descriptors = []
    with zipfile.ZipFile(path) as plugin:
        for entry in archive_entries(plugin):
            if entry.filename.endswith(".jar"):
                # Nested ZIPs need seeking; spool each JAR to disk instead of holding it in RAM.
                with plugin.open(entry) as source, tempfile.TemporaryFile() as jar_file:
                    shutil.copyfileobj(source, jar_file, COPY_BUFFER_SIZE)
                    jar_file.seek(0)
                    with zipfile.ZipFile(jar_file) as jar:
                        for descriptor in jar.infolist():
                            if descriptor.filename == "META-INF/plugin.xml":
                                descriptors.append(ET.fromstring(read_manifest(jar, descriptor)))
    if len(descriptors) != 1:
        raise ValueError("Expected one plugin descriptor in each installable ZIP.")
    return descriptors[0].findtext("id")


def openidea_plugin_id(path):
    with zipfile.ZipFile(path) as plugin:
        manifests = [entry for entry in archive_entries(plugin) if entry.filename == "plugin.toml"]
        if len(manifests) != 1:
            raise ValueError("Expected one root plugin.toml in each OpenIDEA package.")
        manifest = tomllib.loads(read_manifest(plugin, manifests[0]).decode("utf-8"))
    plugin_id = manifest.get("id")
    if not isinstance(plugin_id, str) or not plugin_id:
        raise ValueError("OpenIDEA plugin.toml requires a non-empty string id.")
    return plugin_id


def platform_packages(root, directory, pattern, expected_ids, identify, label):
    folder = root / directory
    if folder.is_symlink():
        raise ValueError(f"Package directory must not be a symlink: {directory}")
    inputs = sorted(folder.glob(pattern))
    if len(inputs) != len(expected_ids):
        raise ValueError(f"Expected exactly three {label} in {directory}, found {len(inputs)}.")
    for path in inputs:
        if path.is_symlink() or not path.is_file():
            raise ValueError(f"Plugin package must be a regular file: {path.name}")
        if "\\" in path.name or ":" in path.name or any(ord(char) < 32 for char in path.name):
            raise ValueError(f"Unsafe package filename: {path.name!r}")
    if {identify(path) for path in inputs} != expected_ids:
        raise ValueError(f"Expected one package for each plugin in {directory}.")
    return inputs


def package_plugins(root, repository):
    if not re.fullmatch(r"[A-Za-z0-9-]+/[A-Za-z0-9_.-]+", repository):
        raise ValueError("Expected GITHUB_REPOSITORY in owner/name format.")
    name = repository.rsplit("/", 1)[-1]
    if name in {".", ".."}:
        raise ValueError("Invalid repository name.")
    versions = re.findall(
        r"^[ \t]*bundleVersion[ \t]*=[ \t]*(\S+)[ \t]*$",
        (root / "gradle.properties").read_text(encoding="utf-8"), re.MULTILINE,
    )
    if len(versions) != 1 or not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+(?:[-+][A-Za-z0-9._+-]+)?", versions[0]):
        raise ValueError("Expected one valid bundleVersion in gradle.properties.")
    version = versions[0]
    intellij = platform_packages(root, "local.dists", "*.zip", PLUGIN_IDS, plugin_id, "plugin ZIPs")
    openidea = platform_packages(root, "local.openidea", "*.oiplugin", OPENIDEA_PLUGIN_IDS, openidea_plugin_id, "OpenIDEA packages")
    inputs = [(f"intellij/{path.name}", path) for path in intellij]
    inputs += [(f"openidea/{path.name}", path) for path in openidea]

    relative = Path("build/distributions") / f"{name}-{version}.zip"
    destination = root / relative
    destination.parent.mkdir(parents=True, exist_ok=True)
    staged_path = None
    try:
        with tempfile.NamedTemporaryFile(dir=destination.parent, prefix=f".{destination.name}.", suffix=".tmp", delete=False) as staged:
            staged_path = Path(staged.name)
            with zipfile.ZipFile(staged, "w", compression=zipfile.ZIP_STORED) as bundle:
                for filename, path in inputs:
                    # Fixed metadata makes retries independent of build times and filesystem modes.
                    entry = zipfile.ZipInfo(filename, date_time=(1980, 1, 1, 0, 0, 0))
                    entry.create_system = 3
                    entry.external_attr = 0o100644 << 16
                    entry.file_size = path.stat().st_size
                    with path.open("rb") as source, bundle.open(entry, "w") as output:
                        shutil.copyfileobj(source, output, COPY_BUFFER_SIZE)
        os.replace(staged_path, destination)
    finally:
        if staged_path is not None:
            staged_path.unlink(missing_ok=True)
    return {
        "version": version, "tag": f"{name}-v{version}",
        "zip": relative.as_posix(), "name": relative.name,
    }


def main():
    root = Path(__file__).resolve().parents[2]
    metadata = package_plugins(root, os.environ["GITHUB_REPOSITORY"])
    if output_path := os.environ.get("GITHUB_OUTPUT"):
        with open(output_path, "a", encoding="utf-8") as output:
            for key, value in metadata.items():
                output.write(f"{key}={value}\n")
    print(f"Created {metadata['zip']}")


if __name__ == "__main__":
    try:
        main()
    except (ValueError, OSError, zipfile.BadZipFile, ET.ParseError) as error:
        raise SystemExit(f"::error::{error}") from error
