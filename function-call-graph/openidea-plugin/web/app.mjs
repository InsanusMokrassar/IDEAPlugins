import { analysisOptions, canNavigate, initialSnapshot, layoutGraph, receiveMessage, siteSummary, sourceLabel, validLocation } from './model.mjs';

const bridge = window.openidea;
const ids = ['project', 'depth', 'caret', 'refresh', 'setup', 'status', 'status-title', 'status-message',
  'setup-panel', 'setup-message', 'setup-shell', 'setup-command', 'copy-setup', 'counts', 'zoom-out',
  'zoom-in', 'zoom-label', 'fit', 'viewport', 'empty', 'diagram', 'selection', 'sites', 'limits', 'diagnostics', 'notice'];
const elements = Object.fromEntries(ids.map(id => [id, document.getElementById(id)]));
function makeClientId() {
  try { if (globalThis.crypto?.randomUUID) return globalThis.crypto.randomUUID(); } catch { /* Opaque webview origin. */ }
  return `calls-${Date.now()}-${Math.random().toString(36).slice(2)}-${Math.random().toString(36).slice(2)}`;
}
const clientId = makeClientId();
let snapshot = initialSnapshot();
let selectedNode = null;
let selectedEdge = null;
let layout = null;
let zoom = 1;
let drag = null;
let firstGraph = true;

function html(tag, className = '', content) {
  const item = document.createElement(tag);
  if (className) item.className = className;
  if (content !== undefined) item.textContent = content;
  return item;
}

function svg(tag, attributes = {}, content) {
  const item = document.createElementNS('http://www.w3.org/2000/svg', tag);
  Object.entries(attributes).forEach(([key, value]) => item.setAttribute(key, String(value)));
  if (content !== undefined) item.textContent = content;
  return item;
}

function post(message) {
  if (typeof bridge?.postMessage !== 'function') return;
  bridge.postMessage(JSON.stringify({ ...message, clientId }));
}

function activate(item, action) {
  item.addEventListener('click', action);
  item.addEventListener('keydown', event => {
    if (event.key === 'Enter' || event.key === ' ') { event.preventDefault(); action(); }
  });
}

function shorten(value, limit) {
  const characters = [...value.replace(/\s+/g, ' ')];
  return characters.length > limit ? `${characters.slice(0, limit - 1).join('')}…` : characters.join('');
}

function sourceButton(location, prefix = '') {
  const button = html('button', 'source-link', `${prefix}${sourceLabel(location)}`);
  button.type = 'button';
  button.disabled = !canNavigate(snapshot) || !validLocation(location);
  button.title = button.disabled ? 'Save and Refresh before opening sources.' : sourceLabel(location);
  button.addEventListener('click', () => {
    if (canNavigate(snapshot) && validLocation(location)) post({ op: 'open', location });
  });
  return button;
}

function refresh(atCaret = false, nodeId = null) {
  const depth = Number(elements.depth.value);
  const options = atCaret ? { depth } : analysisOptions(snapshot, depth, nodeId);
  snapshot = { ...snapshot, depth, status: 'loading', stale: true, message: 'Resolving saved Java and Kotlin sources…' };
  elements.notice.textContent = '';
  render();
  post({ op: 'refresh', ...options });
}

function renderDiagram() {
  elements.diagram.replaceChildren();
  const graph = snapshot.graph;
  layout = graph ? layoutGraph(graph) : null;
  elements.empty.hidden = !!layout;
  elements.diagram.toggleAttribute('hidden', !layout);
  if (!layout) return;
  elements.diagram.setAttribute('viewBox', `0 0 ${layout.width} ${layout.height}`);
  const definitions = svg('defs');
  for (const kind of ['call', 'reference']) {
    const marker = svg('marker', { id: `arrow-${kind}`, markerWidth: 9, markerHeight: 7, refX: 8, refY: 3.5, orient: 'auto' });
    marker.append(svg('path', { d: 'M 0 0 L 9 3.5 L 0 7 z', class: `arrow-${kind}` }));
    definitions.append(marker);
  }
  elements.diagram.append(definitions);
  layout.layers.forEach(({ layer, x }) => {
    const label = layer === 0 ? 'Selected function' : `${layer < 0 ? 'Callers' : 'Callees'} · ${Math.abs(layer)}`;
    elements.diagram.append(svg('text', { x, y: 30, class: 'layer-label' }, label));
  });
  layout.edges.forEach((item, index) => {
    const kind = item.referenceOnly ? 'reference' : 'call';
    const caller = graph.nodes.find(node => node.id === item.edge.caller);
    const callee = graph.nodes.find(node => node.id === item.edge.callee);
    const description = `${caller.label} → ${callee.label}: ${siteSummary(item.edge)}`;
    const group = svg('g', { class: `edge ${kind}${selectedEdge === index ? ' selected' : ''}`, role: 'button', tabindex: 0,
      'aria-label': description, 'aria-pressed': selectedEdge === index });
    group.append(svg('title', {}, description));
    group.append(svg('path', { d: item.path, class: 'edge-hit' }));
    group.append(svg('path', { d: item.path, class: 'edge-line', 'marker-end': `url(#arrow-${kind})` }));
    group.append(svg('text', { x: item.x, y: item.y, class: 'edge-label' }, siteSummary(item.edge)));
    activate(group, () => { selectedEdge = index; selectedNode = null; render(); });
    elements.diagram.append(group);
  });
  layout.nodes.forEach(node => {
    const root = node.id === graph.rootId;
    const group = svg('g', { class: `node${root ? ' root' : ''}${node.library ? ' library' : ''}${selectedNode === node.id ? ' selected' : ''}`,
      role: 'button', tabindex: 0, 'aria-label': `${node.label}${root ? ', root function' : ''}${node.library ? ', library endpoint' : ''}`,
      'aria-pressed': selectedNode === node.id });
    group.append(svg('title', {}, `${node.label}\n${sourceLabel(node.location)}`));
    group.append(svg('rect', { x: node.x, y: node.y, width: node.width, height: node.height, rx: 6 }));
    group.append(svg('text', { x: node.x + 13, y: node.y + 26, class: 'node-label' }, shorten(node.label, 33)));
    group.append(svg('text', { x: node.x + 13, y: node.y + 49, class: 'node-source' }, shorten(sourceLabel(node.location), 37)));
    group.append(svg('text', { x: node.x + 13, y: node.y + 72, class: 'node-kind' },
      node.library ? 'Library endpoint' : root ? 'Root · select to inspect' : 'Select for sources and focus'));
    activate(group, () => { selectedNode = node.id; selectedEdge = null; render(); });
    elements.diagram.append(group);
  });
  resize();
}

function renderDetails() {
  elements.selection.replaceChildren();
  elements.sites.replaceChildren();
  const graph = snapshot.graph;
  if (!graph) {
    elements.selection.append(html('p', 'muted', 'Select a function in the graph.'));
    elements.sites.append(html('p', 'muted', 'Select a function or arrow.'));
    return;
  }
  const node = graph.nodes.find(item => item.id === selectedNode);
  const edge = selectedEdge === null ? null : graph.edges[selectedEdge];
  const label = id => graph.nodes.find(item => item.id === id)?.label ?? id;
  if (node) {
    elements.selection.append(html('p', 'function-name', node.label));
    if (node.library) {
      elements.selection.append(html('p', 'muted', 'Library declaration. Its implementation is outside this source graph.'));
    } else {
      elements.selection.append(sourceButton(node.location, 'Declaration: '));
      const focus = html('button', 'focus-button', node.id === graph.rootId ? 'Current root' : 'Focus this function');
      focus.type = 'button';
      focus.disabled = node.id === graph.rootId || !canNavigate(snapshot);
      focus.addEventListener('click', () => { if (canNavigate(snapshot)) refresh(false, node.id); });
      elements.selection.append(focus);
    }
  } else if (edge) {
    elements.selection.append(html('p', 'function-name', `${label(edge.caller)} → ${label(edge.callee)}`));
    elements.selection.append(html('p', 'muted', siteSummary(edge)));
  } else elements.selection.append(html('p', 'muted', 'Select a function or arrow in the graph.'));

  const edges = edge ? [edge] : node ? graph.edges.filter(item => item.caller === node.id || item.callee === node.id) : [];
  if (!edges.length) elements.sites.append(html('p', 'muted', node ? 'No call sites within the selected depth.' : 'Select a function or arrow.'));
  edges.forEach(item => {
    const row = html('div', 'call-group');
    row.append(html('p', 'route', `${label(item.caller)} → ${label(item.callee)}`));
    item.sites.forEach(site => {
      const entry = html('div', 'site');
      entry.append(html('span', `badge ${site.kind.toLowerCase()}`, site.kind));
      entry.append(sourceButton(site.location));
      row.append(entry);
    });
    elements.sites.append(row);
  });
}

function render() {
  const graph = snapshot.graph;
  if (graph && !graph.nodes.some(node => node.id === selectedNode) && selectedEdge === null) selectedNode = graph.rootId;
  const titles = { idle: 'Choose a function', loading: 'Analyzing saved sources…', ready: 'Function call graph',
    error: 'Analysis failed', stale: 'Sources changed' };
  elements.status.dataset.state = snapshot.status;
  elements.depth.value = String(snapshot.depth);
  elements['status-title'].textContent = titles[snapshot.status];
  elements['status-message'].textContent = snapshot.message || 'Select a node or arrow to inspect its source sites.';
  elements.project.textContent = snapshot.project || 'Current project';
  elements.project.title = snapshot.project;
  const loading = snapshot.status === 'loading';
  for (const key of ['caret', 'refresh', 'depth']) elements[key].disabled = loading || typeof bridge?.postMessage !== 'function';
  elements.setup.disabled = typeof bridge?.postMessage !== 'function';
  elements.refresh.title = canNavigate(snapshot) ? 'Rebuild around the current root' : 'Rebuild at the active editor caret';
  elements.viewport.dataset.stale = String(snapshot.stale);
  elements.viewport.setAttribute('aria-busy', String(loading));
  elements.counts.textContent = graph
    ? `${graph.nodes.length} functions · ${graph.edges.reduce((count, edge) => count + edge.sites.length, 0)} call sites`
    : 'No graph yet';
  renderDiagram();
  renderDetails();
  elements.limits.textContent = graph ? [graph.truncated ? 'The graph reached its size limit. Reduce depth to narrow the result.' : '',
    graph.unresolvedCalls ? `${graph.unresolvedCalls} unresolved call${graph.unresolvedCalls === 1 ? '' : 's'}.` : ''].filter(Boolean).join(' ') : '';
  elements.diagnostics.replaceChildren();
  if (!graph?.diagnostics.length) elements.diagnostics.append(html('p', 'muted', graph ? 'No analyzer diagnostics.' : 'No graph yet.'));
  graph?.diagnostics.forEach(diagnostic => {
    const row = html('div', 'diagnostic');
    row.append(html('p', '', diagnostic.message));
    if (diagnostic.location) row.append(sourceButton(diagnostic.location));
    elements.diagnostics.append(row);
  });
}

function resize() {
  if (!layout) return;
  elements.diagram.setAttribute('width', String(layout.width * zoom));
  elements.diagram.setAttribute('height', String(layout.height * zoom));
  elements['zoom-label'].textContent = `${Math.round(zoom * 100)}%`;
}

function setZoom(value, anchorX = elements.viewport.clientWidth / 2, anchorY = elements.viewport.clientHeight / 2) {
  if (!layout) return;
  const x = (elements.viewport.scrollLeft + anchorX) / zoom;
  const y = (elements.viewport.scrollTop + anchorY) / zoom;
  zoom = Math.max(.2, Math.min(3, value));
  resize();
  elements.viewport.scrollLeft = x * zoom - anchorX;
  elements.viewport.scrollTop = y * zoom - anchorY;
}

function fit() {
  if (!layout) return;
  setZoom(Math.min(1, (elements.viewport.clientWidth - 4) / layout.width, (elements.viewport.clientHeight - 4) / layout.height), 0, 0);
  elements.viewport.scrollLeft = 0;
  elements.viewport.scrollTop = 0;
}

elements.caret.addEventListener('click', () => refresh(true));
elements.refresh.addEventListener('click', () => refresh());
elements.depth.addEventListener('change', () => refresh());
elements.setup.addEventListener('click', () => { elements.notice.textContent = 'Preparing project setup instructions…'; post({ op: 'setup' }); });
elements['copy-setup'].addEventListener('click', async () => {
  try {
    if (!navigator.clipboard?.writeText) throw new Error('Select and copy the displayed command.');
    await navigator.clipboard.writeText(elements['setup-command'].textContent);
    elements.notice.textContent = 'Setup command copied. Run it from your project root, then Refresh.';
  } catch (error) { elements.notice.textContent = error.message; }
});
elements['zoom-in'].addEventListener('click', () => setZoom(zoom * 1.2));
elements['zoom-out'].addEventListener('click', () => setZoom(zoom / 1.2));
elements.fit.addEventListener('click', fit);
elements.viewport.addEventListener('wheel', event => {
  if (!(event.ctrlKey || event.metaKey) || !layout) return;
  event.preventDefault();
  const bounds = elements.viewport.getBoundingClientRect();
  setZoom(zoom * Math.exp(-event.deltaY * .002), event.clientX - bounds.left, event.clientY - bounds.top);
}, { passive: false });
elements.viewport.addEventListener('pointerdown', event => {
  if (event.button !== 0 || !layout || event.target.closest('.node, .edge')) return;
  drag = { id: event.pointerId, x: event.clientX, y: event.clientY, left: elements.viewport.scrollLeft, top: elements.viewport.scrollTop };
  elements.viewport.setPointerCapture(event.pointerId);
  elements.viewport.classList.add('panning');
});
elements.viewport.addEventListener('pointermove', event => {
  if (!drag || drag.id !== event.pointerId) return;
  elements.viewport.scrollLeft = drag.left - (event.clientX - drag.x);
  elements.viewport.scrollTop = drag.top - (event.clientY - drag.y);
});
function stopDrag(event) {
  if (!drag || event.pointerId !== drag.id) return;
  if (elements.viewport.hasPointerCapture(event.pointerId)) elements.viewport.releasePointerCapture(event.pointerId);
  drag = null;
  elements.viewport.classList.remove('panning');
}
['pointerup', 'pointercancel', 'lostpointercapture'].forEach(name => elements.viewport.addEventListener(name, stopDrag));

render();
if (typeof bridge?.onMessage === 'function' && typeof bridge?.postMessage === 'function') {
  bridge.onMessage(raw => {
    let message;
    try { message = JSON.parse(raw); } catch { return; }
    if (message?.clientId === clientId && message.op === 'setup' && typeof message.command === 'string') {
      elements['setup-panel'].hidden = false;
      elements['setup-message'].textContent = typeof message.message === 'string' ? message.message : 'Run this command from your project root, then Refresh.';
      elements['setup-shell'].textContent = `Run in ${message.shell === 'PowerShell' ? 'PowerShell' : 'your terminal'} from the project root.`;
      elements['setup-command'].textContent = message.command;
      elements.notice.textContent = '';
      return;
    }
    const next = receiveMessage(snapshot, message, clientId);
    if (next === snapshot) return;
    if (next.graph !== snapshot.graph) { selectedNode = next.graph?.rootId ?? null; selectedEdge = null; }
    snapshot = next;
    render();
    if (firstGraph && snapshot.graph) { firstGraph = false; requestAnimationFrame(fit); }
  });
  post({ op: 'ready' });
} else {
  snapshot = { ...snapshot, status: 'error', message: 'Open Function Call Graph in OpenIDEA to connect to the analyzer.' };
  render();
}
