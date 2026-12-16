"""Real-JVM proof of the bootstrap, using only the JDK and Python's standard library."""
import hashlib
import io
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
import zipfile


class BootstrapTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        if not all(shutil.which(tool) for tool in ("javac", "java")):
            raise RuntimeError("Java 17+ and javac are required for bootstrap integration tests")
        cls.compilation = tempfile.TemporaryDirectory(prefix="openidea-bootstrap-compile-")
        cls.classes = Path(cls.compilation.name)
        source = Path(__file__).resolve().parents[2] / "bootstrap/src/OpenIdeaAnalyzerBootstrap.java"
        analyzer = cls.classes / "TinyAnalyzer.java"
        analyzer.write_text('public class TinyAnalyzer { public static void main(String[] args) { '
                            'System.out.print("ok:" + String.join("|", args)); } }', encoding="utf-8")
        subprocess.run(["javac", "--release", "17", "-d", str(cls.classes), str(source), str(analyzer)], check=True)
        jar = io.BytesIO()
        with zipfile.ZipFile(jar, "w") as archive:
            archive.writestr("TinyAnalyzer.class", (cls.classes / "TinyAnalyzer.class").read_bytes())
        cls.jar = jar.getvalue()

    @classmethod
    def tearDownClass(cls):
        cls.compilation.cleanup()

    def setUp(self):
        self.directory = tempfile.TemporaryDirectory(prefix="openidea-bootstrap-cache-")
        self.root = Path(self.directory.name)

    def tearDown(self):
        self.directory.cleanup()

    def bundle(self, entries=None):
        buffer = io.BytesIO()
        with zipfile.ZipFile(buffer, "w", compression=zipfile.ZIP_STORED) as archive:
            for name, value in entries or [("lib/tiny.jar", self.jar)]:
                archive.writestr(name, value)
        return buffer.getvalue()

    def stage(self, archive):
        digest = hashlib.sha256(archive).hexdigest()
        cache = self.root / ("analyzer-" + digest)
        count = (len(archive) + (4 << 20) - 1) // (4 << 20)
        for index in range(count):
            cache.with_name(cache.name + f".part-{index:04}").write_bytes(archive[index * (4 << 20):(index + 1) * (4 << 20)])
        return cache, digest, count

    def launch(self, staged, *args):
        cache, digest, count = staged
        return subprocess.run(["java", "-cp", str(self.classes), "OpenIdeaAnalyzerBootstrap",
                               str(cache), digest, str(count), "TinyAnalyzer", *args],
                              text=True, capture_output=True, timeout=30)

    def test_first_run_and_verified_cache_reuse_preserve_arguments(self):
        staged = self.stage(self.bundle())
        result = self.launch(staged, "a path with spaces", 'quote"value', "--", "λ")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout, 'ok:a path with spaces|quote"value|--|λ')
        cache, digest, _ = staged
        self.assertEqual((cache / ".ready").read_text(), digest)
        jar = cache / "lib/tiny.jar"
        before = jar.stat().st_mtime_ns
        self.assertEqual(self.launch(staged).returncode, 0)
        self.assertEqual(jar.stat().st_mtime_ns, before, "verified cache should not be rewritten")
        self.assertEqual(int.from_bytes((self.classes / "OpenIdeaAnalyzerBootstrap.class").read_bytes()[6:8], "big"), 61)

    def test_partial_cache_and_interrupted_extraction_are_repaired(self):
        staged = self.stage(self.bundle())
        cache, digest, _ = staged
        cache.mkdir()
        (cache / ".ready").write_text(digest)
        extracting = cache.with_name(cache.name + ".extracting")
        extracting.mkdir()
        (extracting / "leftover").write_text("unfinished")
        result = self.launch(staged)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual((cache / "lib/tiny.jar").read_bytes(), self.jar)
        self.assertFalse(extracting.exists())

    def test_tampered_cached_jar_is_rebuilt_before_execution(self):
        staged = self.stage(self.bundle())
        self.assertEqual(self.launch(staged).returncode, 0)
        jar = staged[0] / "lib/tiny.jar"
        jar.write_bytes(b"not the bundled analyzer")
        result = self.launch(staged)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(jar.read_bytes(), self.jar)

    def test_corrupt_or_missing_chunk_requests_restage_and_recovers(self):
        archive = self.bundle()
        staged = self.stage(archive)
        self.assertEqual(self.launch(staged).returncode, 0)
        part = staged[0].with_name(staged[0].name + ".part-0000")
        corrupted = bytearray(archive)
        corrupted[-1] ^= 1
        part.write_bytes(corrupted)
        result = self.launch(staged)
        self.assertEqual(result.returncode, 86, result.stderr)
        self.assertTrue(result.stderr.startswith("OPENIDEA_BUNDLE_RETRY:"))
        corrupted = bytearray(archive)
        corrupted[corrupted.index(b"lib/tiny.jar")] = ord("/")
        part.write_bytes(corrupted)
        self.assertEqual(self.launch(staged).returncode, 86, "damaged entry names also require restaging")
        part.unlink()
        self.assertEqual(self.launch(staged).returncode, 86)
        self.stage(archive)
        self.assertEqual(self.launch(staged).returncode, 0)

    def test_multiple_bounded_chunks_are_read_without_a_joined_archive(self):
        padding = io.BytesIO()
        with zipfile.ZipFile(padding, "w") as jar:
            jar.writestr("padding.bin", b"x" * (5 << 20))
        staged = self.stage(self.bundle([("lib/padding.jar", padding.getvalue()), ("lib/tiny.jar", self.jar)]))
        self.assertEqual(staged[2], 2)
        result = self.launch(staged, "split")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout, "ok:split")
        self.assertFalse(list(self.root.glob("*.zip")))

    def test_traversal_absolute_and_nested_paths_are_rejected(self):
        for name in ["../outside.jar", "/outside.jar", "lib/../outside.jar", "lib/nested/evil.jar",
                     "lib/C:evil.jar", "lib/..\\outside.jar", "bin/run"]:
            with self.subTest(name=name):
                staged = self.stage(self.bundle([(name, self.jar)]))
                result = self.launch(staged)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("Unsafe bundled analyzer ZIP path", result.stderr)
                self.assertFalse((staged[0] / ".ready").exists())
        self.assertFalse((self.root / "outside.jar").exists())

    def test_cached_symlinks_are_replaced_without_touching_the_target(self):
        staged = self.stage(self.bundle())
        self.assertEqual(self.launch(staged).returncode, 0)
        outside = self.root / "outside.jar"
        outside.write_bytes(b"keep this file")
        jar = staged[0] / "lib/tiny.jar"
        jar.unlink()
        jar.symlink_to(outside)
        result = self.launch(staged)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertFalse(jar.is_symlink())
        self.assertEqual(outside.read_bytes(), b"keep this file")

    def test_extracted_entry_size_is_bounded(self):
        buffer = io.BytesIO()
        with zipfile.ZipFile(buffer, "w", compression=zipfile.ZIP_DEFLATED) as archive:
            with archive.open("lib/too-large.jar", "w") as jar:
                for _ in range(257):
                    jar.write(b"x" * (1 << 20))
        staged = self.stage(buffer.getvalue())
        result = self.launch(staged)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("extracted size limit", result.stderr)
        self.assertFalse((staged[0] / ".ready").exists())


if __name__ == "__main__":
    unittest.main()
