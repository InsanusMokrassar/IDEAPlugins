import test from 'node:test';
import assert from 'node:assert/strict';
import { buildIndex, canNavigate, filterSites, initialSnapshot, navigationTargets,
  qualifierLabel, receiveMessage, sourceLabel, validLocation } from './model.mjs';

const location = (offset = 0) => ({ path: 'src/Koin.kt', offset, line: offset + 1, column: 1 });
const site = (offset, kind, targets, qualifier = { kind: 'NONE', value: null }) => ({
  id: `src/Koin.kt:${offset}`, kind, types: ['sample.Service'], displayType: 'Service', qualifier,
  operation: kind === 'DEFINITION' ? 'single' : 'get', label: 'Service', location: location(offset), targets,
});
const graph = () => ({ sites: [site(0, 'DEFINITION', ['src/Koin.kt:1']),
  site(1, 'LOOKUP', ['src/Koin.kt:0']), site(2, 'LOOKUP', [])], diagnostics: [] });
const ready = () => receiveMessage(initialSnapshot(), { op: 'graph', clientId: 'page', project: '/project', stale: false, graph: graph() }, 'page');

test('navigation uses only supplied semantic target ids', () => {
  const index = buildIndex(graph());
  assert.deepEqual(navigationTargets(index, 'src/Koin.kt:0').map(item => item.id), ['src/Koin.kt:1']);
  assert.deepEqual(navigationTargets(index, 'src/Koin.kt:2'), []);
  assert.deepEqual(navigationTargets(index, 'missing'), []);
});

test('search includes types qualifiers paths and operations with kind filtering', () => {
  const raw = graph();
  raw.sites[0].qualifier = { kind: 'NAMED', value: 'blue' };
  const index = buildIndex(raw);
  assert.equal(filterSites(index, 'BLUE').length, 1);
  assert.equal(filterSites(index, 'sample.Service', 'DEFINITION').length, 1);
  assert.equal(filterSites(index, 'Koin.kt', 'LOOKUP').length, 2);
  assert.equal(filterSites(index, 'single').length, 1);
  assert.equal(filterSites(index, 'no matches').length, 0);
  assert.equal(qualifierLabel({ kind: 'ANY' }), 'Any qualifier');
  assert.equal(qualifierLabel({ kind: 'RANDOM' }), 'Random qualifier');
  assert.equal(qualifierLabel({ kind: 'DYNAMIC' }), 'Dynamic qualifier');
});

test('malformed duplicate and unknown entries do not become navigation targets', () => {
  const raw = graph();
  raw.sites.push({ ...raw.sites[0] }, { ...site(3, 'LOOKUP', []), location: { ...location(), path: '../other.kt' } });
  raw.sites[0].targets.push('unknown', raw.sites[0].id);
  const index = buildIndex(raw);
  assert.equal(index.sites.length, 3);
  assert.equal(navigationTargets(index, 'src/Koin.kt:0').length, 1);
  assert.deepEqual(buildIndex(null).sites, []);
});

test('source locations are exact relative UTF16 positions', () => {
  assert.equal(validLocation(location()), true);
  assert.equal(sourceLabel(location(4)), 'src/Koin.kt:5:1');
  for (const path of ['/absolute.kt', '../other.kt', 'src\\A.kt', 'C:/A.kt', 'src/./A.kt']) {
    assert.equal(validLocation({ ...location(), path }), false);
  }
  assert.equal(validLocation({ ...location(), column: 0 }), false);
  assert.equal(validLocation({ ...location(), offset: 1.2 }), false);
});

test('messages from another host client cannot replace the index or setup command', () => {
  const current = ready();
  assert.equal(receiveMessage(current, { op: 'graph', clientId: 'other', graph: graph(), stale: false }, 'page'), current);
  assert.equal(receiveMessage(current, { op: 'setup', clientId: 'other', command: 'wrong project' }, 'page'), current);
});

test('navigation is disabled throughout loading errors and stale snapshots', () => {
  let current = ready();
  assert.equal(canNavigate(current), true);
  current = receiveMessage(current, { op: 'status', clientId: 'page', state: 'loading', message: 'Working' }, 'page');
  assert.equal(canNavigate(current), false);
  current = receiveMessage(current, { op: 'status', clientId: 'page', state: 'error', message: 'Missing classpath' }, 'page');
  current = receiveMessage(current, { op: 'graph', clientId: 'page', stale: true, graph: graph() }, 'page');
  assert.equal(current.status, 'error');
  assert.equal(current.message, 'Missing classpath');
  current = receiveMessage(current, { op: 'status', clientId: 'page', state: 'stale', message: 'Changed' }, 'page');
  assert.equal(current.message, 'Missing classpath');
  assert.equal(canNavigate(current), false);
});

test('setup instructions remain literal text and persist across a refresh', () => {
  const command = './gradlew --init-script "/path with spaces/export.gradle" openideaAnalysisModel';
  let current = receiveMessage(ready(), { op: 'setup', clientId: 'page', command, shell: 'terminal', message: 'Run from root', scriptPath: '/cache/export.gradle' }, 'page');
  assert.equal(current.setup.command, command);
  assert.equal(canNavigate(current), true);
  current = receiveMessage(current, { op: 'graph', clientId: 'page', stale: false, graph: graph() }, 'page');
  assert.equal(current.setup.command, command);
  assert.equal(initialSnapshot().message.includes('analyzerDirectory'), false);
});

test('diagnostics remain visible without fabricated sites', () => {
  const index = buildIndex({ diagnostics: [{ message: 'Cannot resolve get. Check compile classpath.', location: location() }] });
  assert.deepEqual(index.sites, []);
  assert.equal(index.diagnostics[0].location.path, 'src/Koin.kt');
});
