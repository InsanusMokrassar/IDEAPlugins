import test from 'node:test';
import assert from 'node:assert/strict';
import { analysisOptions, buildGraph, canNavigate, initialSnapshot, layoutGraph, receiveMessage, siteSummary, validLocation } from './model.mjs';

const location = (offset = 0) => ({ path: 'src/Flow.kt', offset, line: 1, column: offset + 1 });
function raw() {
  return { rootId: 'root', depth: 2, nodes: [
    { id: 'before', label: 'before()', location: location(0), layer: -1, library: false },
    { id: 'root', label: 'root()', location: location(10), layer: 0, library: false },
    { id: 'next', label: 'next()', location: location(20), layer: 1, library: false },
    { id: 'library', label: 'System.gc()', location: null, layer: 2, library: true },
  ], edges: [
    { caller: 'before', callee: 'root', sites: [{ kind: 'CALL', location: location(2) }] },
    { caller: 'root', callee: 'next', sites: [{ kind: 'CALL', location: location(12) }, { kind: 'CALL', location: location(14) }, { kind: 'REFERENCE', location: location(16) }] },
    { caller: 'root', callee: 'root', sites: [{ kind: 'CALL', location: location(18) }] },
    { caller: 'next', callee: 'library', sites: [{ kind: 'REFERENCE', location: location(22) }] },
  ], diagnostics: [{ message: 'Unknown function', location: location(24) }], unresolvedCalls: 1, truncated: true };
}
const ready = () => ({ graph: buildGraph(raw()), depth: 2, project: '/project', stale: false, status: 'ready', message: '' });

test('overloads and duplicate labels retain independent IDs and every site', () => {
  const data = raw();
  data.nodes[2].label = data.nodes[0].label;
  const graph = buildGraph(data);
  assert.equal(graph.nodes.length, 4);
  assert.notEqual(graph.nodes[0].id, graph.nodes[2].id);
  assert.equal(graph.edges[1].sites.length, 3);
  assert.equal(siteSummary(graph.edges[1]), '2 calls · 1 reference');
  assert.equal(graph.unresolvedCalls, 1);
  assert.equal(graph.truncated, true);
});

test('layer layout preserves edge directions and draws finite self recursion', () => {
  const graph = buildGraph(raw());
  const layout = layoutGraph(graph);
  const node = id => layout.nodes.find(item => item.id === id);
  assert.ok(node('before').x < node('root').x);
  assert.ok(node('root').x < node('next').x);
  assert.ok(layout.edges[2].path.includes(' C '));
  assert.ok(layout.edges[3].referenceOnly);
  assert.equal(layout.edges[1].referenceOnly, false);
  assert.ok(layout.edges.every(edge => !/NaN|Infinity/.test(edge.path)));
  assert.ok(Number.isFinite(layout.width) && Number.isFinite(layout.height));
});

test('same-layer cycles and a single library root are drawable', () => {
  const data = raw();
  data.nodes[2].layer = -1;
  const layout = layoutGraph(buildGraph(data));
  assert.ok(layout.edges.every(edge => !/NaN|Infinity/.test(edge.path)));
  const singleton = buildGraph({ rootId: 'lib', depth: 2, nodes: [{ id: 'lib', label: 'Library.call()', location: null, layer: 0, library: true }],
    edges: [], diagnostics: [], unresolvedCalls: 0, truncated: false });
  assert.equal(layoutGraph(singleton).nodes.length, 1);
});

test('focus preserves UTF16 coordinates and never targets stale or library nodes', () => {
  const snapshot = ready();
  assert.deepEqual(analysisOptions(snapshot, 3, 'next'), { depth: 3, file: 'src/Flow.kt', line: 1, column: 21 });
  assert.deepEqual(analysisOptions(snapshot, 2, 'library'), { depth: 2 });
  assert.deepEqual(analysisOptions({ ...snapshot, stale: true }, 2, 'next'), { depth: 2 });
  assert.throws(() => analysisOptions(snapshot, 6));
  assert.throws(() => analysisOptions(snapshot, 1.5));
});

test('messages are isolated by client and errors survive late stale graphs', () => {
  const initial = initialSnapshot();
  assert.equal(receiveMessage(initial, { op: 'graph', clientId: 'other', graph: raw() }, 'mine'), initial);
  let state = receiveMessage(initial, { op: 'graph', clientId: 'mine', graph: raw(), project: '/a', stale: false }, 'mine');
  assert.ok(canNavigate(state));
  state = receiveMessage(state, { op: 'status', clientId: 'mine', state: 'error', message: 'Resolution failed' }, 'mine');
  state = receiveMessage(state, { op: 'graph', clientId: 'mine', graph: raw(), project: '/a', stale: true }, 'mine');
  assert.equal(state.status, 'error');
  assert.equal(state.message, 'Resolution failed');
  assert.equal(canNavigate(state), false);
  state = receiveMessage(state, { op: 'status', clientId: 'mine', state: 'stale' }, 'mine');
  assert.equal(state.message, 'Resolution failed');
});

test('malformed graph blocks links while preserving the previous snapshot', () => {
  const current = ready();
  const next = receiveMessage(current, { op: 'graph', clientId: 'mine', graph: {}, stale: false }, 'mine');
  assert.equal(next.status, 'error');
  assert.equal(next.graph, current.graph);
  assert.equal(canNavigate(next), false);
  for (const change of [
    graph => { graph.edges[0].callee = 'missing'; },
    graph => { graph.nodes[1].id = 'before'; },
    graph => { graph.rootId = 'absent'; },
    graph => { graph.depth = 0; },
    graph => { graph.depth = 6; },
    graph => { graph.depth = 1.5; },
    graph => { graph.nodes[0].location.path = '../outside.kt'; },
    graph => { graph.edges[0].sites[0].kind = 'GUESS'; },
  ]) {
    const graph = raw(); change(graph); assert.throws(() => buildGraph(graph));
  }
});

test('Show at default depth updates an open depth-three view without late stale resets', () => {
  const message = (depth, stale = false) => ({ op: 'graph', clientId: 'mine', graph: { ...raw(), depth }, stale });
  let state = receiveMessage(initialSnapshot(), message(3), 'mine');
  assert.equal(state.depth, 3);
  state = receiveMessage(state, message(2), 'mine');
  assert.equal(state.depth, 2);
  assert.equal(state.graph.depth, 2);
  state = receiveMessage(state, message(3, true), 'mine');
  assert.equal(state.depth, 2);
});

test('locations require project-relative paths and positive one-based positions', () => {
  assert.ok(validLocation(location(9)));
  for (const path of ['../outside.kt', '/outside.kt', 'C:/outside.kt', 'a\\b.java', 'a/../b.kt', '']) {
    assert.equal(validLocation({ ...location(), path }), false, path);
  }
  assert.equal(validLocation({ ...location(), line: 0 }), false);
  assert.equal(validLocation({ ...location(), offset: -1 }), false);
});
