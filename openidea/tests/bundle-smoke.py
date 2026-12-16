"""Run each packaged analyzer through the same bootstrap used by the installed plugins."""
import hashlib
import json
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[2]
BOOTSTRAP = ROOT / 'openidea/bootstrap/build/classes/java/main'
CHUNK = 4 << 20


def stage(archive, directory):
    with archive.open('rb') as stream:
        digest = hashlib.file_digest(stream, 'sha256').hexdigest()
    cache = directory / ('analyzer-' + digest)
    count = 0
    with archive.open('rb') as stream:
        while part := stream.read(CHUNK):
            cache.with_name(f'{cache.name}.part-{count:04}').write_bytes(part)
            count += 1
    return [str(cache), digest, str(count)]


def run(staged, main, *arguments):
    result = subprocess.run(['java', '-Xmx2g', '-Djava.awt.headless=true', '-Dfile.encoding=UTF-8',
                             '-cp', str(BOOTSTRAP), 'OpenIdeaAnalyzerBootstrap', *staged, main, *arguments],
                            text=True, capture_output=True, timeout=60)
    if result.returncode:
        raise AssertionError(result.stderr)
    return json.loads(result.stdout)


with tempfile.TemporaryDirectory(prefix='openidea-bundle-smoke-') as directory:
    temporary = Path(directory)
    project = temporary / 'project with spaces'
    project.mkdir()
    (project / 'Screens.kt').write_text('''package sample
import dev.inmo.navigation.core.NavigationNode
import dev.inmo.navigation.core.NavigationChain
import dev.inmo.navigation.mvvm.compose.ComposeView
interface Base
class HomeConfig : Base
class DetailConfig : Base
class DetailView(chain: NavigationChain<Base>, config: DetailConfig) : ComposeView<DetailConfig, Base, VM>(config, chain)
fun go(node: NavigationNode<HomeConfig, Base>) { node.chain.push(DetailConfig()); node.chain.pop() }
''', encoding='utf-8')
    nav = stage(ROOT / 'navigation-flow-diagram/cli/build/openidea/analyzer-runtime.zip', temporary)
    graph = run(nav, 'dev.inmo.idea.navigation.flow.diagram.cli.MainKt', '--format', 'json', '--source-hashes', '--', str(project))
    assert len(graph['transitions']) == 2, graph
    assert graph['views'][0]['viewName'] == 'sample.DetailView', graph
    assert set(graph['sourceHashes']) == {'Screens.kt'}
    (project / 'Screens.kt').unlink()
    (project / 'Main.kt').write_text('package sample\nfun entry() { Api.target() }\n', encoding='utf-8')
    (project / 'Api.java').write_text('package sample; public class Api { public static void target() {} }', encoding='utf-8')
    semantic = stage(ROOT / 'openidea/analyzer/build/openidea/analyzer-runtime.zip', temporary)
    graph = run(semantic, 'dev.inmo.openidea.cli.MainKt', 'calls', str(project), '--file', 'Main.kt',
                '--line', '2', '--column', '5', '--source-hashes')
    assert len(graph['nodes']) == 2 and len(graph['edges']) == 1, graph
    assert set(graph['sourceHashes']) == {'Main.kt', 'Api.java'}, graph
    index = run(semantic, 'dev.inmo.openidea.cli.MainKt', 'koin', str(project), '--source-hashes')
    assert index['sites'] == [], index
    assert set(index['sourceHashes']) == {'Main.kt', 'Api.java'}, index

    # Exercise the complete installed-plugin flow: export actual Gradle scopes, then
    # resolve an uncompiled source dependency through the bundled analyzer.
    gradle_project = temporary / 'Gradle project'
    fixture = {
        'settings.gradle': "rootProject.name = 'bundle-smoke'\ninclude 'api', 'app'\n",
        'build.gradle': "subprojects { apply plugin: 'java-library' }\n",
        'api/build.gradle': '',
        'app/build.gradle': "dependencies { implementation project(':api') }\n",
        'api/src/main/java/sample/Api.java': 'package sample; public class Api { public static void target() {} }',
        'app/src/main/java/sample/App.java': 'package sample; public class App { public void entry() { Api.target(); } }',
        'app/src/test/java/sample/IgnoredTest.java': 'package sample; class IgnoredTest {}',
    }
    for name, text in fixture.items():
        path = gradle_project / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding='utf-8')
    exported = subprocess.run([str(ROOT / 'gradlew'), '--project-dir', str(gradle_project), '--offline',
                               '--no-daemon', '--max-workers=2', '--console=plain', '--init-script',
                               str(ROOT / 'openidea/gradle/export-model.gradle'), 'exportOpenIdeaAnalysis'],
                              text=True, capture_output=True, timeout=120)
    assert exported.returncode == 0, exported.stdout + exported.stderr
    assert not (gradle_project / 'api/build/classes').exists()
    column = fixture['app/src/main/java/sample/App.java'].index('entry') + 1
    graph = run(semantic, 'dev.inmo.openidea.cli.MainKt', 'calls', str(gradle_project), '--file',
                'app/src/main/java/sample/App.java', '--line', '1', '--column', str(column), '--source-hashes')
    assert len(graph['nodes']) == 2 and len(graph['edges']) == 1, graph
    assert any(node.get('location', {}).get('path') == 'api/src/main/java/sample/Api.java' for node in graph['nodes']), graph
    assert '.openidea/analysis.json' in graph['sourceHashes'] and 'app/build.gradle' in graph['sourceHashes'], graph
    assert 'app/src/test/java/sample/IgnoredTest.java' not in graph['sourceHashes'], graph
    print('Embedded navigation, calls and Koin passed; exported Gradle scopes resolve uncompiled module sources.')
