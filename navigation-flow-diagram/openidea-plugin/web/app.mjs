import {
  canOpenSources, displayLocation, filterGraph, initialSnapshot, isDrawable,
  layoutGraph, receiveMessage, shortName, sourceLabel, toMermaid,
  transitionDescription, validLocation,
} from './model.mjs';

const bridge = window.openidea;
const svgNamespace = 'http://www.w3.org/2000/svg';
const ids = ['project', 'refresh', 'copy', 'export', 'status', 'status-title', 'status-message',
  'filter', 'clear-filter', 'zoom-out', 'zoom-in', 'zoom-label', 'fit', 'counts', 'viewport',
  'empty', 'diagram', 'sources', 'transitions', 'unresolved', 'diagnostics',
  'transition-count', 'unresolved-count', 'diagnostic-count', 'notice'];
const elements = Object.fromEntries(ids.map(id => [id, document.getElementById(id)]));

function makeClientId() {
  try {
    if (globalThis.crypto?.randomUUID) return globalThis.crypto.randomUUID();
    if (globalThis.crypto?.getRandomValues) {
      return [...globalThis.crypto.getRandomValues(new Uint32Array(4))].map(value => value.toString(16)).join('-');
    }
  } catch {
    // Some opaque webview origins expose crypto but disallow these methods.
  }
  return `navigation-${Date.now().toString(36)}-${Math.random().toString(36).slice(2)}-${Math.random().toString(36).slice(2)}`;
}

const clientId = makeClientId();
let snapshot = initialSnapshot();
let visible = null;
let layout = null;
let selectedName = null;
let zoom = 1;
let firstGraph = true;
let drag = null;

function element(tag, className, content) {
  const item = document.createElement(tag);
  if (className) item.className = className;
  if (content !== undefined) item.textContent = content;
  return item;
}

function svgElement(tag, attributes = {}, content) {
  const item = document.createElementNS(svgNamespace, tag);
  Object.entries(attributes).forEach(([key, value]) => item.setAttribute(key, String(value)));
  if (content !== undefined) item.textContent = content;
  return item;
}

function shorten(value, maxLength) {
  const chars = Array.from(value.replace(/\s+/g, ' '));
  return chars.length > maxLength ? `${chars.slice(0, maxLength - 1).join('')}…` : chars.join('');
}

function plural(count, singular, multiple = `${singular}s`) {
  return `${count} ${count === 1 ? singular : multiple}`;
}

function post(message) {
  if (typeof bridge?.postMessage !== 'function') return false;
  bridge.postMessage(JSON.stringify({ ...message, clientId }));
  return true;
}

function notice(message, error = false) {
  elements.notice.textContent = message;
  elements.notice.dataset.error = String(error);
}

function openSource(location) {
  if (!canOpenSources(snapshot) || !validLocation(location)) return;
  post({ op: 'open', location });
}

function sourceButton(location, prefix = '') {
  const button = element('button', 'source-link', `${prefix}${sourceLabel(location, snapshot.project)}`);
  button.type = 'button';
  button.disabled = !canOpenSources(snapshot) || !validLocation(location);
  button.title = button.disabled && validLocation(location)
    ? 'Save your files and Refresh before opening sources.' : displayLocation(location);
  button.addEventListener('click', () => openSource(location));
  return button;
}

function renderStatus() {
  const titles = { idle: 'Waiting for analyzer', loading: 'Analyzing saved files…',
    error: 'Refresh failed', stale: 'Snapshot is stale', ready: 'Saved-file snapshot' };
  elements.status.dataset.state = snapshot.status;
  elements['status-title'].textContent = titles[snapshot.status];
  elements['status-message'].textContent = snapshot.message || (snapshot.status === 'ready'
    ? 'Save and Refresh after editing. Source links refer to this snapshot.' : 'Save your files and Refresh.');
  elements.project.textContent = snapshot.project || 'Waiting for project';
  elements.project.title = snapshot.project;
  elements.refresh.disabled = snapshot.status === 'loading' || typeof bridge?.postMessage !== 'function';
  elements.refresh.textContent = snapshot.status === 'loading' ? 'Refreshing…' : 'Refresh';
  elements.copy.disabled = !snapshot.graph;
  elements.export.disabled = !snapshot.graph;
  elements.viewport.setAttribute('aria-busy', String(snapshot.status === 'loading'));
}

function keyboardClick(item, action) {
  item.addEventListener('click', action);
  item.addEventListener('keydown', event => {
    if (event.key === 'Enter' || event.key === ' ') {
      event.preventDefault();
      action(event);
    }
  });
}

function selectNode(name) {
  selectedName = name;
  elements.diagram.querySelectorAll('.node').forEach(node => {
    node.classList.toggle('selected', node.dataset.name === name);
    node.setAttribute('aria-pressed', String(node.dataset.name === name));
  });
  renderSources();
}

function renderDiagram() {
  elements.diagram.replaceChildren();
  const hasNodes = !!visible?.nodes.length;
  elements.diagram.toggleAttribute('hidden', !hasNodes);
  elements.empty.hidden = hasNodes;
  ['zoom-in', 'zoom-out', 'fit'].forEach(id => { elements[id].disabled = !hasNodes; });
  if (!hasNodes) {
    layout = null;
    if (snapshot.status === 'loading') elements.empty.textContent = 'Analyzing saved project files…';
    else if (!snapshot.graph) elements.empty.textContent = snapshot.status === 'error'
      ? 'The diagram could not be loaded. See the error above, then Refresh.'
      : 'Save your project files and Refresh to build the diagram.';
    else if (visible.query) elements.empty.textContent = `No screens match “${visible.query}”.\nTry a configuration, view name or source path.`;
    else elements.empty.textContent = 'No navigation screens were found in production sources.\nReview the operations and analyzer diagnostics below.';
    return;
  }

  layout = layoutGraph(visible);
  elements.diagram.setAttribute('viewBox', `0 0 ${layout.width} ${layout.height}`);
  const defs = svgElement('defs');
  ['navigation', 'containment'].forEach(kind => {
    const marker = svgElement('marker', { id: `arrow-${kind}`, viewBox: '0 0 10 10',
      refX: 9, refY: 5, markerWidth: 7, markerHeight: 7, orient: 'auto-start-reverse' });
    marker.append(svgElement('path', { d: 'M 0 0 L 10 5 L 0 10 z', class: `arrow-${kind}` }));
    defs.append(marker);
  });
  elements.diagram.append(defs);

  const edges = svgElement('g', { class: 'edges' });
  layout.edges.forEach(edge => {
    const kind = edge.transition.kind === 'CONTAINMENT' ? 'containment' : 'navigation';
    const disabled = !canOpenSources(snapshot) || !validLocation(edge.transition.location);
    const group = svgElement('g', { class: `edge ${kind}`, role: 'button', tabindex: disabled ? -1 : 0,
      'aria-disabled': disabled, 'aria-label': `${transitionDescription(edge.transition)}. Open call site.` });
    group.append(svgElement('title', {}, `${transitionDescription(edge.transition)}\n${displayLocation(edge.transition.location)}`));
    group.append(svgElement('path', { d: edge.path, class: 'edge-hit' }));
    group.append(svgElement('path', { d: edge.path, class: 'edge-line', 'marker-end': `url(#arrow-${kind})` }));
    group.append(svgElement('text', { x: edge.labelX, y: edge.labelY, class: 'edge-label' }, shorten(edge.transition.operation, 22)));
    keyboardClick(group, () => openSource(edge.transition.location));
    edges.append(group);
  });
  elements.diagram.append(edges);

  layout.nodes.forEach(node => {
    const classes = ['node', ...(selectedName === node.name ? ['selected'] : []),
      ...(visible.matchedNames.has(node.name) ? ['matched'] : [])];
    const group = svgElement('g', { class: classes.join(' '), role: 'button', tabindex: 0,
      'aria-label': `Show all sources for ${node.name}`, 'aria-pressed': selectedName === node.name });
    group.dataset.name = node.name;
    const viewNames = [...new Set(node.views.map(item => item.viewName))];
    const sourceCount = node.declarations.filter(validLocation).length
      + node.views.reduce((count, item) => count + Number(validLocation(item.declaration)) + Number(validLocation(item.registration)), 0);
    group.append(svgElement('title', {}, [node.name, ...viewNames, 'Select to see all declarations and registrations.'].join('\n')));
    group.append(svgElement('rect', { x: node.x, y: node.y, width: node.width, height: node.height, rx: 7 }));
    group.append(svgElement('text', { x: node.x + 13, y: node.y + 26, class: 'node-title' }, shorten(shortName(node.name), 33)));
    group.append(svgElement('text', { x: node.x + 13, y: node.y + 50, class: 'node-views' },
      shorten(viewNames.length ? viewNames.map(shortName).join(' · ') : 'No registered view', 38)));
    group.append(svgElement('text', { x: node.x + 13, y: node.y + 75, class: 'node-sources' },
      sourceCount ? `${plural(sourceCount, 'source link')} · select to inspect` : 'Referenced by call sites · select to inspect'));
    keyboardClick(group, () => selectNode(node.name));
    elements.diagram.append(group);
  });
  resizeDiagram();
}

function renderSources() {
  const target = elements.sources;
  target.replaceChildren();
  const node = visible?.nodes.find(item => item.name === selectedName);
  if (!node) {
    target.append(element('p', 'muted', 'Select a screen in the diagram to see every declaration, view and registration.'));
    return;
  }
  target.append(element('p', 'screen-name', node.name));
  target.append(element('h3', '', 'Configuration declarations'));
  if (!node.declarations.length) target.append(element('p', 'muted', 'No declaration resolved. This screen is known from a binding or call site.'));
  node.declarations.forEach(location => {
    const row = element('div', 'source-entry');
    row.append(sourceButton(location));
    target.append(row);
  });
  target.append(element('h3', '', plural(node.views.length, 'view binding')));
  if (!node.views.length) target.append(element('p', 'muted', 'No registered view was resolved.'));
  node.views.forEach(view => {
    const row = element('div', 'source-entry');
    row.append(element('p', 'source-name', view.viewName));
    row.append(sourceButton(view.declaration, 'View: '));
    if (view.registration) row.append(sourceButton(view.registration, 'Registration: '));
    target.append(row);
  });
}

function renderTransitions(target, transitions, emptyMessage) {
  target.replaceChildren();
  if (!transitions.length) {
    target.append(element('p', 'muted', emptyMessage));
    return;
  }
  transitions.forEach(transition => {
    const row = element('div', 'operation');
    const title = element('div', 'operation-title');
    title.append(element('strong', '', transition.operation || '(unnamed operation)'));
    title.append(element('span', 'kind', transition.kind));
    const destination = transition.kind === 'BACK' ? 'runtime back destination' : transition.targetConfig ?? 'unresolved destination';
    row.append(title, element('p', 'operation-route', `${transition.sourceConfig ?? 'unresolved source'} → ${destination}`));
    row.append(sourceButton(transition.location));
    target.append(row);
  });
}

function renderDiagnostics() {
  elements.diagnostics.replaceChildren();
  const diagnostics = visible?.diagnostics ?? [];
  elements['diagnostic-count'].textContent = String(diagnostics.length);
  if (!diagnostics.length) elements.diagnostics.append(element('p', 'muted', snapshot.graph ? 'No analyzer diagnostics.' : 'No snapshot yet.'));
  diagnostics.forEach(diagnostic => {
    const row = element('div', 'diagnostic');
    row.append(element('p', '', diagnostic.message));
    if (diagnostic.location) row.append(sourceButton(diagnostic.location));
    elements.diagnostics.append(row);
  });
}

function render() {
  visible = snapshot.graph ? filterGraph(snapshot.graph, elements.filter.value) : null;
  if (!visible?.nodes.some(node => node.name === selectedName)) selectedName = null;
  renderStatus();
  elements['clear-filter'].hidden = !elements.filter.value;
  const transitions = visible?.transitions.filter(item => isDrawable(item)) ?? [];
  const unresolved = visible?.transitions.filter(item => !isDrawable(item)) ?? [];
  elements.counts.textContent = visible
    ? `${visible.nodes.length} of ${plural(snapshot.graph.nodes.length, 'screen')} · ${plural(transitions.length, 'arrow')}${visible.query ? ` · ${plural(visible.matchedNames.size, 'match', 'matches')} + neighbors` : ''}`
    : 'No snapshot yet';
  elements['transition-count'].textContent = String(transitions.length);
  elements['unresolved-count'].textContent = String(unresolved.length);
  renderDiagram();
  renderSources();
  renderTransitions(elements.transitions, transitions, snapshot.graph ? 'No resolved transitions in this view.' : 'No snapshot yet.');
  renderTransitions(elements.unresolved, unresolved, snapshot.graph ? 'No back or unresolved operations in this view.' : 'No snapshot yet.');
  renderDiagnostics();
}

function resizeDiagram() {
  if (!layout) return;
  elements.diagram.setAttribute('width', String(layout.width * zoom));
  elements.diagram.setAttribute('height', String(layout.height * zoom));
  elements['zoom-label'].textContent = `${Math.round(zoom * 100)}%`;
}

function setZoom(value, anchorX = elements.viewport.clientWidth / 2, anchorY = elements.viewport.clientHeight / 2) {
  if (!layout) return;
  const previous = zoom;
  zoom = Math.max(.2, Math.min(3, value));
  const scrollX = (elements.viewport.scrollLeft + anchorX) / previous;
  const scrollY = (elements.viewport.scrollTop + anchorY) / previous;
  resizeDiagram();
  elements.viewport.scrollLeft = scrollX * zoom - anchorX;
  elements.viewport.scrollTop = scrollY * zoom - anchorY;
}

function fitDiagram() {
  if (!layout) return;
  setZoom(Math.min(1, (elements.viewport.clientWidth - 4) / layout.width,
    (elements.viewport.clientHeight - 4) / layout.height), 0, 0);
  elements.viewport.scrollLeft = 0;
  elements.viewport.scrollTop = 0;
}

elements.refresh.addEventListener('click', () => {
  snapshot = { ...snapshot, status: 'loading', stale: true, message: 'Analyzing saved files…' };
  notice('');
  render();
  post({ op: 'refresh' });
});
elements.filter.addEventListener('input', () => { render(); fitDiagram(); });
elements['clear-filter'].addEventListener('click', () => {
  elements.filter.value = '';
  render();
  fitDiagram();
  elements.filter.focus();
});
elements['zoom-in'].addEventListener('click', () => setZoom(zoom * 1.2));
elements['zoom-out'].addEventListener('click', () => setZoom(zoom / 1.2));
elements.fit.addEventListener('click', fitDiagram);
elements.viewport.addEventListener('wheel', event => {
  if (!(event.ctrlKey || event.metaKey) || !layout) return;
  event.preventDefault();
  const bounds = elements.viewport.getBoundingClientRect();
  setZoom(zoom * Math.exp(-event.deltaY * .002), event.clientX - bounds.left, event.clientY - bounds.top);
}, { passive: false });
elements.viewport.addEventListener('pointerdown', event => {
  if (event.button !== 0 || !layout || event.target.closest('.node, .edge')) return;
  drag = { id: event.pointerId, x: event.clientX, y: event.clientY,
    left: elements.viewport.scrollLeft, top: elements.viewport.scrollTop };
  elements.viewport.setPointerCapture(event.pointerId);
  elements.viewport.classList.add('panning');
});
elements.viewport.addEventListener('pointermove', event => {
  if (!drag || drag.id !== event.pointerId) return;
  elements.viewport.scrollLeft = drag.left - (event.clientX - drag.x);
  elements.viewport.scrollTop = drag.top - (event.clientY - drag.y);
});
function endDrag(event) {
  if (!drag || drag.id !== event.pointerId) return;
  if (elements.viewport.hasPointerCapture(event.pointerId)) elements.viewport.releasePointerCapture(event.pointerId);
  drag = null;
  elements.viewport.classList.remove('panning');
}
elements.viewport.addEventListener('pointerup', endDrag);
elements.viewport.addEventListener('pointercancel', endDrag);
elements.viewport.addEventListener('lostpointercapture', endDrag);

elements.copy.addEventListener('click', async () => {
  if (!visible) return;
  try {
    if (!navigator.clipboard?.writeText) throw new Error('Clipboard access is unavailable in this view. Use Export Mermaid.');
    await navigator.clipboard.writeText(toMermaid(visible));
    notice(`Copied the visible ${plural(visible.nodes.length, 'screen')} and operations as Mermaid.`);
  } catch (error) {
    notice(`Could not copy Mermaid: ${error instanceof Error ? error.message : String(error)}`, true);
  }
});
elements.export.addEventListener('click', async () => {
  if (!visible) return;
  try {
    if (typeof bridge?.saveFile !== 'function') throw new Error('The OpenIDEA save dialog is unavailable.');
    const path = await bridge.saveFile({ name: 'navigation-flow.mmd', data: toMermaid(visible),
      filters: [{ name: 'Mermaid', extensions: ['mmd'] }] });
    notice(path === null ? 'Export cancelled.' : 'Visible screens and operations exported as Mermaid.');
  } catch (error) {
    notice(`Could not export Mermaid: ${error instanceof Error ? error.message : String(error)}`, true);
  }
});

render();
if (typeof bridge?.onMessage === 'function' && typeof bridge?.postMessage === 'function') {
  bridge.onMessage(raw => {
    let message;
    try { message = JSON.parse(raw); } catch { return; }
    const next = receiveMessage(snapshot, message, clientId);
    if (next === snapshot) return;
    snapshot = next;
    render();
    if (firstGraph && visible?.nodes.length) {
      firstGraph = false;
      requestAnimationFrame(fitDiagram);
    }
  });
  post({ op: 'ready' });
} else {
  snapshot = { ...snapshot, status: 'error', message: 'Open Navigation Flow Diagram from the OpenIDEA plugin to connect the analyzer.' };
  render();
}
