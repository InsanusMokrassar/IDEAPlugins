"""Isolated Gradle 9.5 exporter fixtures; no repository build is executed."""
import hashlib
import json
import os
from pathlib import Path
import subprocess
import tempfile
import tomllib
import unittest
import zipfile


class ExportModelTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.script = Path(__file__).with_name('export-model.gradle').resolve()
        catalog = cls.script.parents[2] / 'gradle/libs.versions.toml'
        with catalog.open('rb') as versions:
            cls.kotlin_version = tomllib.load(versions)['versions']['kotlin']
        candidates = list((Path.home() / '.gradle/wrapper/dists/gradle-9.5.0-bin').glob('*/gradle-9.5.0/bin/gradle'))
        cls.gradle = os.environ.get('GRADLE_EXECUTABLE') or (str(candidates[0]) if candidates else None)
        if cls.gradle is None:
            raise RuntimeError('Set GRADLE_EXECUTABLE to a cached Gradle 9.5 binary')

    def setUp(self):
        self.directory = tempfile.TemporaryDirectory(prefix='openidea-gradle-export-')
        self.root = Path(self.directory.name)

    def tearDown(self):
        self.directory.cleanup()

    def write(self, name, text):
        path = self.root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding='utf-8')
        return path

    def jar(self, name):
        path = self.root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        with zipfile.ZipFile(path, 'w') as jar:
            jar.writestr('META-INF/MANIFEST.MF', 'Manifest-Version: 1.0\n')
        return path

    def run_export(self, *properties, success=True):
        offline = [] if os.environ.get('OPENIDEA_EXPORT_TEST_ONLINE') == 'true' else ['--offline']
        result = subprocess.run([self.gradle, *offline, '--no-daemon', '--max-workers=2', '--console=plain',
                                 '--init-script', str(self.script), 'exportOpenIdeaAnalysis', *properties],
                                cwd=self.root, text=True, capture_output=True, timeout=120)
        output = result.stdout + result.stderr
        if success:
            self.assertEqual(result.returncode, 0, output)
            self.assertNotIn('> Task :app:compile', output)
            return json.loads((self.root / '.openidea/analysis.json').read_text())
        self.assertNotEqual(result.returncode, 0, output)
        return output

    def kotlin_settings(self):
        self.write('settings.gradle', '''pluginManagement {
            repositories { mavenCentral(); gradlePluginPortal() }
            resolutionStrategy.eachPlugin {
                if (requested.id.id.startsWith('org.jetbrains.kotlin')) useModule("org.jetbrains.kotlin:kotlin-gradle-plugin:${requested.version}")
            }
        }
        rootProject.name = 'kotlin-fixture'
        ''')

    def test_java_projects_keep_sources_dependencies_generated_roots_and_order(self):
        self.write('settings.gradle', "rootProject.name = 'export-fixture'\ninclude 'api', 'app'\n")
        self.write('build.gradle', "subprojects { apply plugin: 'java-library'; tasks.withType(JavaCompile).configureEach { doFirst { throw new GradleException('Compilation must not run') } } }\n")
        self.write('api/build.gradle', '')
        self.write('app/build.gradle', '''dependencies {
            implementation project(':api')
            implementation files(rootProject.file('libs/z-first.jar'), rootProject.file('libs/a-second.jar'))
            compileOnly files(rootProject.file('classes'))
        }
        sourceSets.main.java.srcDir(layout.buildDirectory.dir('generated/sources/demo/main'))
        ''')
        self.write('gradle.properties', '\ufefffixture=value\r\nother=value\r')
        self.write('app/gradle.properties', 'sub=value\n')
        self.write('gradle/libs.versions.toml', '[versions]\nexample = "1"\n')
        self.jar('libs/z-first.jar')
        self.jar('libs/a-second.jar')
        (self.root / 'classes').mkdir()
        model = self.run_export()
        modules = {module['name']: module for module in model['modules']}
        self.assertEqual(set(modules), {':api:main', ':api:test', ':app:main', ':app:test'})
        self.assertEqual(modules[':app:main']['classpath'], ['classes', 'libs/z-first.jar', 'libs/a-second.jar'])
        self.assertEqual(modules[':app:main']['dependencies'], [':api:main'])
        self.assertIn(':app:main', modules[':app:test']['dependencies'])
        self.assertTrue(modules[':app:test']['test'])
        self.assertFalse(modules[':app:main']['test'])
        self.assertIn('app/build/generated/sources/demo/main', modules[':app:main']['sourceRoots'])
        self.assertFalse((self.root / 'app/build').exists(), 'export must not execute source generation or compilation')
        self.assertFalse(any('build/classes' in entry or 'build/libs' in entry for module in modules.values() for entry in module['classpath']))
        for name in ['settings.gradle', 'build.gradle', 'api/build.gradle', 'app/build.gradle', 'gradle.properties', 'app/gradle.properties', 'gradle/libs.versions.toml']:
            text = (self.root / name).read_text().removeprefix('\ufeff').replace('\r\n', '\n').replace('\r', '\n')
            self.assertEqual(model['buildInputs'][name], hashlib.sha256(text.encode()).hexdigest())

    def test_kotlin_jvm_sources_and_libraries_are_exported_without_compiling(self):
        self.kotlin_settings()
        self.write('build.gradle', f"plugins {{ id 'org.jetbrains.kotlin.jvm' version '{self.kotlin_version}' }}\n"
                   "repositories { mavenCentral() }\nsourceSets.main.java.srcDir(projectDir)\n")
        model = self.run_export()
        modules = {module['name']: module for module in model['modules']}
        self.assertIn('src/main/kotlin', modules[':main']['sourceRoots'])
        self.assertIn('src/main/java', modules[':main']['sourceRoots'])
        self.assertIn('.', modules[':main']['sourceRoots'])
        self.assertTrue(any('kotlin-stdlib' in entry for entry in modules[':main']['classpath']))
        self.assertIn(':main', modules[':test']['dependencies'])
        self.assertFalse((self.root / 'build/classes').exists())

    def test_kmp_requires_one_jvm_target_and_exports_its_common_source_closure(self):
        self.kotlin_settings()
        self.write('build.gradle', f"plugins {{ id 'org.jetbrains.kotlin.multiplatform' version '{self.kotlin_version}' }}\n" + '''
        repositories { mavenCentral() }
        kotlin {
            jvm('desktop'); jvm('server')
            sourceSets {
                commonMain.dependencies { implementation files('libs/common.jar') }
                desktopMain.dependencies { implementation files('libs/desktop.jar') }
                serverMain.dependencies { implementation files('libs/server.jar') }
            }
        }
        ''')
        for name in ['common', 'desktop', 'server']:
            self.jar('libs/' + name + '.jar')
        self.assertIn('choose one JVM target', self.run_export(success=False))
        self.assertFalse((self.root / '.openidea/analysis.json').exists())
        model = self.run_export('-Popenidea.jvmTarget=desktop')
        modules = {module['name']: module for module in model['modules']}
        self.assertEqual(set(modules), {':desktop:main', ':desktop:test'})
        self.assertIn('src/commonMain/kotlin', modules[':desktop:main']['sourceRoots'])
        self.assertIn('src/desktopMain/kotlin', modules[':desktop:main']['sourceRoots'])
        self.assertIn('libs/common.jar', modules[':desktop:main']['classpath'])
        self.assertIn('libs/desktop.jar', modules[':desktop:main']['classpath'])
        self.assertNotIn('libs/server.jar', modules[':desktop:main']['classpath'])
        self.assertIn(':desktop:main', modules[':desktop:test']['dependencies'])

    def test_missing_dependency_keeps_previous_model_intact(self):
        self.write('settings.gradle', "rootProject.name = 'missing-fixture'\n")
        self.write('build.gradle', "plugins { id 'java' }\ndependencies { implementation files('missing.jar') }\n")
        model = self.write('.openidea/analysis.json', 'previous model')
        self.assertIn('Classpath entry does not exist', self.run_export(success=False))
        self.assertEqual(model.read_text(), 'previous model')


if __name__ == '__main__':
    unittest.main()
