import test from 'node:test';
import assert from 'node:assert/strict';
import {
  buildGraph, canOpenSources, commentText, displayLocation, filterGraph, initialSnapshot,
  isDrawable, layoutGraph, mermaidText, receiveMessage, sourceLabel, toMermaid,
  transitionDescription, validLocation,
} from './model.mjs';

const location = (path = '/project/src/main.kt', offset = 0) => ({ path, offset, line: offset + 1, column: 1 });
const config = (name, path) => ({ name, declaration: location(path) });
const transition = (sourceConfig, targetConfig, kind = 'NAVIGATION', operation = 'push', offset = 0) => ({
  sourceConfig, targetConfig, kind, operation, location: location('/project/src/calls.kt', offset),
});

test('combines screen names while retaining all platform declarations and registrations', () => {
  const raw = {
    configurations: [config('Main', '/project/iosMain/Main.kt'), config('Main', '/project/commonMain/Main.kt'), config('__proto__')],
    views: [
      { configName: 'Main', viewName: 'MainView', declaration: location('/project/iosMain/View.kt'), registration: location('/project/iosMain/Module.kt', 9) },
      { configName: 'Main', viewName: 'MainView', declaration: location('/project/androidMain/View.kt'), registration: location('/project/androidMain/Module.kt', 12) },
    ],
    transitions: [transition('Main', 'NamedOnlyByCall'), transition('Main', 'NotAStaticDestination', 'BACK')],
  };
  const before = JSON.stringify(raw);
  const graph = buildGraph(raw);
  assert.deepEqual(graph.nodes.map(node => node.name), ['Main', 'NamedOnlyByCall', '__proto__']);
  const main = graph.nodes[0];
  assert.equal(main.declarations.length, 2);
  assert.deepEqual(main.views.map(view => view.declaration.path), ['/project/androidMain/View.kt', '/project/iosMain/View.kt']);
  assert.equal(main.views[0].registration.offset, 12);
  assert.equal(main.views[1].registration.offset, 9);
  assert.equal(JSON.stringify(raw), before, 'building must not mutate native data');
  assert.deepEqual(buildGraph({ ...raw, configurations: [...raw.configurations].reverse(), views: [...raw.views].reverse() }), graph);
});

test('screen filter retains exactly immediate neighbors and preserves unresolved operations', () => {
  const graph = buildGraph({
    configurations: ['A', 'B', 'C', 'D', 'Z'].map(name => config(name)),
    transitions: [transition('A', 'B'), transition('B', 'C'), transition('C', 'D'), transition('Z', 'A'),
      transition('B', null), transition('B', 'Z', 'BACK'), transition(null, 'A'), transition(null, null)],
    diagnostics: [{ location: null, message: 'Unowned diagnostic' }],
  });
  const filtered = filterGraph(graph, ' b ');
  assert.deepEqual([...filtered.matchedNames], ['B']);
  assert.deepEqual(filtered.nodes.map(node => node.name), ['A', 'B', 'C']);
  assert.equal(filtered.transitions.filter(item => isDrawable(item)).length, 2);
  assert.equal(filtered.transitions.length, 6, 'known local operations plus globally unowned call remain visible');
  assert.equal(filtered.diagnostics.length, 1);
  assert.equal(filtered.transitions.some(item => item.sourceConfig === 'Z'), false);
  assert.equal(filtered.transitions.some(item => item.kind === 'BACK'), true);
  assert.equal(filterGraph(graph, '').nodes.length, 5);
  assert.equal(filterGraph(graph, 'missing').nodes.length, 0);
  assert.equal(filterGraph(graph, 'missing').transitions.length, 1, 'unowned call cannot safely be assigned to a filtered screen');
});

test('view names, declaration paths and registration paths can find the owning screen', () => {
  const graph = buildGraph({
    configurations: [config('screen.Home', '/project/commonMain/Home.kt'), config('screen.Profile')],
    views: [{ configName: 'screen.Home', viewName: 'ui.HomeView', declaration: location('/project/iosMain/Actual.kt'), registration: location('/project/Module.kt') }],
    transitions: [transition('screen.Home', 'screen.Profile')],
  });
  for (const query of ['HOMEVIEW', 'iosMain', 'Module.kt', 'commonMain']) {
    assert.deepEqual([...filterGraph(graph, query).matchedNames], ['screen.Home']);
    assert.equal(filterGraph(graph, query).nodes.length, 2);
  }
});

test('BACK never becomes an edge or fabricates a named destination', () => {
  const graph = buildGraph({ transitions: [transition('A', 'Imagined', 'BACK'), transition(null, null), transition(null, 'Real')] });
  assert.deepEqual(graph.nodes.map(node => node.name), ['A', 'Real']);
  assert.equal(layoutGraph(graph).edges.length, 0);
  assert.match(transitionDescription(graph.transitions.find(item => item.kind === 'BACK')), /runtime back destination/);
  const mermaid = toMermaid(graph);
  assert.equal(mermaid.includes('Imagined'), false);
  assert.match(mermaid, /%% BACK: A -> runtime back destination via push/);
  assert.match(mermaid, /%% NAVIGATION: unresolved source -> Real/);
  assert.match(mermaid, /%% NAVIGATION: unresolved source -> unresolved destination/);
  assert.equal(mermaid.includes('-->'), false);
});

test('Mermaid matches the analyzer format and keeps all source set comments', () => {
  const graph = buildGraph({
    configurations: [config('B'), config('A')],
    views: [
      { configName: 'A', viewName: 'AView', declaration: location('/project/ios/View.kt'), registration: location('/project/ios/Module.kt') },
      { configName: 'A', viewName: 'AView', declaration: location('/project/android/View.kt'), registration: location('/project/android/Module.kt') },
    ],
    transitions: [transition('A', 'B', 'NAVIGATION', 'push', 0), transition('A', 'B', 'CONTAINMENT', 'child', 1)],
  });
  assert.equal(toMermaid(graph), [
    'flowchart LR',
    '    %% Solid arrows: navigation; dashed arrows: child containment.',
    '    n0["A<br/>AView"]',
    '    n1["B"]',
    '    %% configuration A @ /project/src/main.kt:1:1 (offset 0)',
    '    %% configuration B @ /project/src/main.kt:1:1 (offset 0)',
    '    %% view AView for A @ /project/android/View.kt:1:1 (offset 0)',
    '    %% registration AView for A @ /project/android/Module.kt:1:1 (offset 0)',
    '    %% view AView for A @ /project/ios/View.kt:1:1 (offset 0)',
    '    %% registration AView for A @ /project/ios/Module.kt:1:1 (offset 0)',
    '    n0 -->|"push @ /project/src/calls.kt:1:1 (offset 0)"| n1',
    '    n0 -.->|"child @ /project/src/calls.kt:2:1 (offset 1)"| n1',
    '',
  ].join('\n'));
});

test('hostile labels and source paths stay encoded data in Mermaid', () => {
  const hostile = '"#<>&|\\`%\n\r\t\0\u2028\u2029';
  assert.equal(mermaidText(hostile), '#34;#35;#60;#62;#38;#124;#92;#96;#37;<br/>#13;#9;#0;#8232;#8233;');
  assert.equal(commentText('%%{init}\n\r\t\0\u2028\u2029'), '\\u0025\\u0025{init}\\u000a\\u000d\\u0009\\u0000\\u2028\\u2029');
  const name = 'screen["]\n%%{init: evil}<script>';
  const path = '/project/quote"\n%%{init: evil}<img>.kt';
  const graph = buildGraph({
    configurations: [config(name, path), config('Target')],
    transitions: [{ ...transition(name, 'Target'), operation: hostile, location: location(path) }],
    diagnostics: [{ location: location(path), message: 'warning\n%%{init: evil}\u2028after' }],
  });
  const mermaid = toMermaid(graph);
  assert.equal(mermaid.split('\n').some(line => line.trim().startsWith('%%{init')), false);
  assert.equal(mermaid.includes('\u2028'), false);
  assert.match(mermaid, /#60;script#62;/);
  assert.match(mermaid, /quote#34;<br\/>#37;#37;/);
  assert.match(mermaid, /quote"\\u000a\\u0025\\u0025/);
  assert.equal(mermaid.split('\n').filter(line => line.includes('-->')).length, 1);
});

test('filtered Mermaid contains visible screens, bindings, operations and diagnostics only', () => {
  const graph = buildGraph({
    configurations: ['A', 'B', 'C', 'D'].map(name => config(name, '/src/x.kt')),
    transitions: [transition('A', 'B'), transition('B', 'C'), transition('C', 'D')],
    diagnostics: [{ location: null, message: 'Visible for every filter' }],
  });
  const mermaid = toMermaid(filterGraph(graph, 'A'));
  assert.match(mermaid, /n0\["A"\]/);
  assert.match(mermaid, /n1\["B"\]/);
  assert.equal(mermaid.includes('["C"]'), false);
  assert.equal(mermaid.includes('configuration D @'), false);
  assert.equal(mermaid.split('\n').filter(line => line.includes('-->')).length, 1);
  assert.match(mermaid, /diagnostic: Visible for every filter/);
});

test('layout handles cycles, self loops, parallel calls and disconnected screens', () => {
  const graph = buildGraph({
    configurations: ['A', 'B', 'C', 'Disconnected'].map(name => config(name)),
    transitions: [transition('A', 'B'), transition('B', 'C'), transition('C', 'A'),
      ...Array.from({ length: 12 }, (_, index) => transition('A', 'A', 'CONTAINMENT', 'child', index + 1)),
      transition('A', 'A', 'BACK'), transition('B', null)],
  });
  const layout = layoutGraph(graph);
  assert.equal(layout.nodes.length, 4);
  assert.equal(layout.edges.length, 15);
  assert.deepEqual(layoutGraph(graph), layout);
  assert.ok(layout.width > 0 && layout.height > 0);
  for (const node of layout.nodes) {
    assert.ok(node.x >= 0 && node.y >= 0 && node.x + node.width <= layout.width && node.y + node.height <= layout.height);
  }
  for (const edge of layout.edges) {
    assert.equal(/NaN|undefined|Infinity/.test(edge.path), false);
    assert.ok(edge.labelX >= 0 && edge.labelY >= 0);
    assert.ok(edge.path.match(/-?\d+(?:\.\d+)?/g).every(value => Number(value) >= 0));
  }
});

test('invalid locations cannot open, while exact hostile but valid paths are preserved', () => {
  const hostile = location('javascript:alert(1)\n<script>.kt', 9);
  assert.equal(validLocation(hostile), true, 'paths are opaque host data, never URLs');
  assert.deepEqual(buildGraph({ configurations: [{ name: 'A', declaration: hostile }] }).configurations[0].declaration, hostile);
  assert.equal(displayLocation(hostile), 'javascript:alert(1)\n<script>.kt:10:1 (offset 9)');
  for (const invalid of [null, {}, { ...hostile, path: '' }, { ...hostile, path: '/x\0.kt' },
    { ...hostile, offset: -1 }, { ...hostile, offset: 1.2 }, { ...hostile, offset: Number.MAX_SAFE_INTEGER + 1 },
    { ...hostile, offset: '9' }, { ...hostile, line: 0 }, { ...hostile, column: NaN }]) {
    assert.equal(validLocation(invalid), false);
  }
  assert.equal(sourceLabel(location('/project/a.kt'), '/project'), 'a.kt:1:1');
  assert.equal(sourceLabel(location('/project-other/a.kt'), '/project'), '/project-other/a.kt:1:1');
  assert.equal(sourceLabel(location('C:\\project\\a.kt'), 'C:\\project'), 'a.kt:1:1');
});

test('only messages for this exact client can change a window snapshot', () => {
  const current = initialSnapshot();
  for (const clientId of [undefined, '', 'other-window', null]) {
    assert.equal(receiveMessage(current, { op: 'status', state: 'loading', clientId }, 'this-window'), current);
    assert.equal(receiveMessage(current, { op: 'graph', graph: {}, stale: false, clientId }, 'this-window'), current);
  }
  assert.equal(receiveMessage(current, null, 'this-window'), current);
  assert.equal(receiveMessage(current, { op: 'unknown', clientId: 'this-window' }, 'this-window'), current);
  const loading = receiveMessage(current, { op: 'status', state: 'loading', message: 'Reading saved files', clientId: 'this-window' }, 'this-window');
  assert.equal(loading.status, 'loading');
  assert.equal(canOpenSources(loading), false);
});

test('errors survive stale graph deliveries until a successful refresh', () => {
  const receive = (current, payload) => receiveMessage(current, { ...payload, clientId: 'page' }, 'page');
  const graphMessage = { op: 'graph', project: '/project', graph: { configurations: [config('A')] }, stale: false };
  let state = receive(initialSnapshot(), graphMessage);
  assert.equal(canOpenSources(state), true);
  state = receive(state, { op: 'status', state: 'loading', message: 'Loading' });
  assert.equal(canOpenSources(state), false);
  state = receive(state, { ...graphMessage, stale: true });
  assert.equal(state.status, 'loading');
  state = receive(state, { op: 'status', state: 'error', message: 'Gradle failed: concrete failure' });
  state = receive(state, { ...graphMessage, stale: true });
  state = receive(state, { op: 'status', state: 'stale', message: 'A source was edited' });
  assert.equal(state.status, 'error');
  assert.equal(state.message, 'Gradle failed: concrete failure');
  assert.equal(state.graph.nodes.length, 1, 'cached diagram stays available');
  assert.equal(canOpenSources(state), false);
  state = receive(state, graphMessage);
  assert.equal(state.status, 'ready');
  assert.equal(state.message, '');
  assert.equal(state.project, '/project');
  assert.equal(canOpenSources(state), true);
});

test('unspecified staleness fails closed and empty or malformed records remain renderable', () => {
  const state = receiveMessage(initialSnapshot(), { op: 'graph', clientId: 'page', graph: {} }, 'page');
  assert.equal(state.stale, true);
  assert.equal(canOpenSources(state), false);
  assert.deepEqual(buildGraph(null).nodes, []);
  const malformed = buildGraph({ configurations: [null, { name: 'A', declaration: {} }],
    views: [null, { configName: 'B', viewName: 'BView' }],
    transitions: [null, { sourceConfig: 'Ignored', kind: 'OTHER' }], diagnostics: [null, {}] });
  assert.deepEqual(malformed.nodes.map(node => node.name), ['A', 'B']);
  assert.equal(malformed.nodes[0].declarations[0], null);
  assert.equal(layoutGraph(buildGraph()).edges.length, 0);
  assert.ok(toMermaid(malformed).startsWith('flowchart LR\n'));
});
