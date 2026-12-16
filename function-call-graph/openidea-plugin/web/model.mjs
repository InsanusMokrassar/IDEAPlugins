const kinds = new Set(['CALL', 'REFERENCE']);
const array = Array.isArray;

export function validLocation(value) {
  return value !== null && typeof value === 'object'
    && typeof value.path === 'string' && value.path.length > 0 && !/[\\\0:]/.test(value.path)
    && value.path.split('/').every(part => part !== '' && part !== '.' && part !== '..')
    && Number.isSafeInteger(value.offset) && value.offset >= 0
    && Number.isSafeInteger(value.line) && value.line >= 1
    && Number.isSafeInteger(value.column) && value.column >= 1;
}

export function sourceLabel(location) {
  return validLocation(location) ? `${location.path}:${location.line}:${location.column}` : 'Library declaration';
}

export function buildGraph(raw) {
  const invalid = () => { throw new Error('The analyzer returned an invalid call graph. Refresh with the bundled analyzer.'); };
  if (!raw || typeof raw !== 'object' || !array(raw.nodes) || !array(raw.edges) || !array(raw.diagnostics)
    || typeof raw.rootId !== 'string' || !Number.isInteger(raw.depth) || raw.depth < 1 || raw.depth > 5 || typeof raw.truncated !== 'boolean'
    || !Number.isSafeInteger(raw.unresolvedCalls) || raw.unresolvedCalls < 0 || raw.nodes.length > 120) invalid();
  const ids = new Set();
  const nodes = raw.nodes.map(node => {
    if (!node || typeof node.id !== 'string' || !node.id || ids.has(node.id) || typeof node.label !== 'string'
      || !Number.isInteger(node.layer) || Math.abs(node.layer) > 5 || typeof node.library !== 'boolean'
      || (node.library ? node.location != null : !validLocation(node.location))) invalid();
    ids.add(node.id);
    return { id: node.id, label: node.label, location: node.location ?? null, layer: node.layer, library: node.library };
  });
  if (!ids.has(raw.rootId) || nodes.find(node => node.id === raw.rootId).layer !== 0) invalid();
  let sites = 0;
  const edges = raw.edges.map(edge => {
    if (!edge || !ids.has(edge.caller) || !ids.has(edge.callee) || !array(edge.sites) || !edge.sites.length) invalid();
    const locations = edge.sites.map(site => {
      if (!site || !kinds.has(site.kind) || !validLocation(site.location)) invalid();
      sites += 1;
      return { kind: site.kind, location: site.location };
    });
    return { caller: edge.caller, callee: edge.callee, sites: locations };
  });
  if (sites > 1500) invalid();
  const diagnostics = raw.diagnostics.map(item => {
    if (!item || typeof item.message !== 'string' || (item.location != null && !validLocation(item.location))) invalid();
    return { message: item.message, location: item.location ?? null };
  });
  return { rootId: raw.rootId, depth: raw.depth, nodes, edges, truncated: raw.truncated, unresolvedCalls: raw.unresolvedCalls, diagnostics };
}

export function siteSummary(edge) {
  const calls = edge.sites.filter(site => site.kind === 'CALL').length;
  const refs = edge.sites.length - calls;
  return [calls ? `${calls} call${calls === 1 ? '' : 's'}` : '', refs ? `${refs} reference${refs === 1 ? '' : 's'}` : '']
    .filter(Boolean).join(' · ');
}

export function layoutGraph(graph) {
  const layers = [...new Set(graph.nodes.map(node => node.layer))].sort((a, b) => a - b);
  const counts = new Map(layers.map(layer => [layer, graph.nodes.filter(node => node.layer === layer).length]));
  const maxRows = Math.max(1, ...counts.values());
  const rows = new Map();
  const nodes = graph.nodes.map(node => {
    const row = rows.get(node.layer) ?? 0;
    rows.set(node.layer, row + 1);
    return { ...node, x: 50 + layers.indexOf(node.layer) * 380,
      y: 90 + (row + (maxRows - counts.get(node.layer)) / 2) * 140, width: 266, height: 88 };
  });
  const byId = new Map(nodes.map(node => [node.id, node]));
  const edges = graph.edges.map(edge => {
    const from = byId.get(edge.caller), to = byId.get(edge.callee);
    let path, x, y;
    if (from.id === to.id) {
      x = from.x + 190; y = from.y - 23;
      path = `M ${from.x + 150} ${from.y} C ${from.x + 150} ${from.y - 48}, ${from.x + 310} ${from.y - 48}, ${from.x + 310} ${from.y + 32} L ${from.x + from.width} ${from.y + 32}`;
    } else if (from.x === to.x) {
      const right = from.x + from.width;
      x = right + 65; y = (from.y + to.y) / 2 + 38;
      path = `M ${right} ${from.y + 44} C ${right + 85} ${from.y + 44}, ${right + 85} ${to.y + 44}, ${right} ${to.y + 44}`;
    } else {
      const forward = from.x < to.x;
      const start = forward ? from.x + from.width : from.x;
      const end = forward ? to.x : to.x + to.width;
      const bend = (forward ? 1 : -1) * Math.max(45, Math.abs(end - start) / 2);
      x = (start + end) / 2; y = (from.y + to.y) / 2 + 36;
      path = `M ${start} ${from.y + 44} C ${start + bend} ${from.y + 44}, ${end - bend} ${to.y + 44}, ${end} ${to.y + 44}`;
    }
    return { edge, path, x, y, referenceOnly: edge.sites.every(site => site.kind === 'REFERENCE') };
  });
  return { nodes, edges, layers: layers.map((layer, index) => ({ layer, x: 50 + index * 380 })),
    width: Math.max(440, layers.length * 380 + 35), height: Math.max(280, maxRows * 140 + 100) };
}

export function initialSnapshot() {
  return { graph: null, depth: 2, project: '', status: 'idle', stale: true,
    message: 'Place the caret on a Java or Kotlin function, then choose At caret.' };
}

export function receiveMessage(current, message, clientId) {
  if (!message || typeof message !== 'object' || message.clientId !== clientId) return current;
  if (message.op === 'graph') {
    try {
      const graph = buildGraph(message.graph);
      const stale = message.stale !== false;
      const preserve = stale && ['loading', 'error'].includes(current.status);
      return { graph, depth: stale ? current.depth : graph.depth, project: typeof message.project === 'string' ? message.project : '', stale,
        status: stale ? preserve ? current.status : 'stale' : 'ready',
        message: stale ? preserve ? current.message : 'Sources changed. Save your changes and Refresh at the caret.' : '' };
    } catch (error) {
      return { ...current, stale: true, status: 'error', message: error.message };
    }
  }
  if (message.op === 'status' && ['idle', 'loading', 'error', 'stale'].includes(message.state)) {
    if (message.state === 'stale' && current.status === 'error') return { ...current, stale: true };
    return { ...current, status: message.state, stale: true, message: typeof message.message === 'string' ? message.message : '' };
  }
  return current;
}

export function canNavigate(snapshot) {
  return snapshot.graph !== null && snapshot.status === 'ready' && !snapshot.stale;
}

export function analysisOptions(snapshot, depth, nodeId = null) {
  if (!Number.isInteger(depth) || depth < 1 || depth > 5) throw new Error('Depth must be between 1 and 5.');
  if (!canNavigate(snapshot)) return { depth };
  const node = snapshot.graph.nodes.find(item => item.id === (nodeId ?? snapshot.graph.rootId));
  if (!node || !validLocation(node.location)) return { depth };
  return { depth, file: node.location.path, line: node.location.line, column: node.location.column };
}
