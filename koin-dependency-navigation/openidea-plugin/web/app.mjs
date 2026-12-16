import { buildIndex, canNavigate, filterSites, initialSnapshot, navigationTargets,
  qualifierLabel, receiveMessage, sourceLabel, validLocation } from './model.mjs';

const bridge = window.openidea;
const elements = Object.fromEntries(['project', 'refresh', 'status', 'status-title', 'status-message',
  'search', 'kind', 'clear', 'counts', 'sites', 'empty', 'details', 'diagnostics', 'diagnostic-count',
  'setup', 'setup-panel', 'setup-message', 'setup-command', 'copy-setup', 'setup-notice']
  .map(id => [id, document.getElementById(id)]));

function newClientId() {
  try {
    if (globalThis.crypto?.randomUUID) return crypto.randomUUID();
    if (globalThis.crypto?.getRandomValues) return [...crypto.getRandomValues(new Uint32Array(4))].join('-');
  } catch { /* Opaque webview origins may disallow crypto. */ }
  return `koin-${Date.now().toString(36)}-${Math.random().toString(36).slice(2)}-${Math.random().toString(36).slice(2)}`;
}
const clientId = newClientId();
let snapshot = initialSnapshot();
let selected = null;
let setupBusy = false;

function node(tag, className, value) {
  const element = document.createElement(tag);
  if (className) element.className = className;
  if (value !== undefined) element.textContent = value;
  return element;
}

function post(message) {
  if (typeof bridge?.postMessage === 'function') bridge.postMessage(JSON.stringify({ ...message, clientId }));
}

function sourceButton(location, label = sourceLabel(location)) {
  const button = node('button', 'source-link', label);
  button.type = 'button';
  button.disabled = !canNavigate(snapshot) || !validLocation(location);
  button.title = button.disabled ? 'Save your files and Refresh before navigating.' : sourceLabel(location);
  button.addEventListener('click', () => {
    if (canNavigate(snapshot) && validLocation(location)) post({ op: 'open', location });
  });
  return button;
}

function badge(kind) {
  const label = node('span', `badge ${kind.toLowerCase()}`, kind === 'DEFINITION' ? 'Definition' : 'Lookup');
  return label;
}

function select(id) {
  selected = id; render();
  const button = [...elements.sites.querySelectorAll('button.site')].find(item => item.dataset.siteId === id);
  button?.focus({ preventScroll: true });
  button?.scrollIntoView({ block: 'nearest' });
}

function renderDetails(index) {
  elements.details.replaceChildren();
  const site = index.byId.get(selected);
  if (!site) { elements.details.append(node('p', 'muted', 'Select an indexed site.')); return; }
  const heading = node('div', 'site-heading');
  heading.append(badge(site.kind), node('strong', '', site.displayType));
  elements.details.append(heading, node('p', 'operation', site.operation),
    node('p', 'qualifier', qualifierLabel(site.qualifier)), sourceButton(site.location));
  const types = node('div', 'types');
  site.types.forEach(type => types.append(node('code', 'type', type)));
  elements.details.append(types);
  const targets = navigationTargets(index, site.id);
  const targetKind = site.kind === 'DEFINITION' ? 'lookup' : 'definition';
  elements.details.append(node('h3', '', `${targets.length} matching ${targetKind}${targets.length === 1 ? '' : 's'}`));
  if (!targets.length) {
    elements.details.append(node('p', 'muted', 'No matching targets in the indexed source files.'));
    return;
  }
  const list = node('ul', 'target-list');
  for (const target of targets) {
    const row = node('li', 'target');
    const title = node('button', 'target-title', `${target.operation} · ${target.displayType}`);
    title.type = 'button';
    title.title = 'Inspect this site and its targets';
    title.addEventListener('click', () => { elements.search.value = ''; elements.kind.value = 'ALL'; select(target.id); });
    row.append(title, node('span', 'muted', qualifierLabel(target.qualifier)), sourceButton(target.location));
    list.append(row);
  }
  elements.details.append(list);
}

function render() {
  const index = snapshot.graph ?? buildIndex();
  const sites = filterSites(index, elements.search.value, elements.kind.value);
  if (!sites.some(site => site.id === selected)) selected = sites[0]?.id ?? null;
  const titles = { idle: 'Ready to index', loading: 'Indexing saved sources…', ready: 'Index ready',
    stale: 'Refresh required', error: 'Action failed' };
  elements.status.dataset.state = snapshot.status;
  elements['status-title'].textContent = titles[snapshot.status];
  elements['status-message'].textContent = snapshot.message || 'Definitions and lookups are matched by resolved type and qualifier.';
  elements.project.textContent = snapshot.project || 'Waiting for project';
  elements.project.title = snapshot.project;
  elements.refresh.disabled = snapshot.status === 'loading' || typeof bridge?.postMessage !== 'function';
  elements.refresh.textContent = snapshot.status === 'loading' ? 'Refreshing…' : 'Refresh';
  elements.setup.disabled = setupBusy || snapshot.status === 'loading' || typeof bridge?.postMessage !== 'function';
  elements.setup.textContent = setupBusy ? 'Preparing setup…' : 'Project setup';
  elements['setup-panel'].hidden = !snapshot.setup;
  if (snapshot.setup) {
    elements['setup-message'].textContent = snapshot.setup.message;
    elements['setup-command'].textContent = snapshot.setup.command;
    elements['setup-command'].setAttribute('aria-label', `Setup command for ${snapshot.setup.shell || 'your terminal'}`);
  }
  elements.sites.setAttribute('aria-busy', String(snapshot.status === 'loading'));
  elements.clear.hidden = !elements.search.value;
  const definitions = index.sites.filter(site => site.kind === 'DEFINITION').length;
  elements.counts.textContent = snapshot.graph
    ? `${definitions} definitions · ${index.sites.length - definitions} lookups · ${sites.length} shown` : 'No index yet';
  elements.sites.replaceChildren();
  for (const site of sites) {
    const row = node('li');
    const button = node('button', 'site');
    button.type = 'button';
    button.dataset.siteId = site.id;
    button.setAttribute('aria-pressed', String(site.id === selected));
    const heading = node('span', 'site-heading');
    heading.append(badge(site.kind), node('strong', '', site.displayType));
    button.append(heading, node('span', 'site-description', `${site.operation} · ${qualifierLabel(site.qualifier)}`),
      node('span', 'site-path', sourceLabel(site.location)),
      node('span', 'target-count', `${site.targets.length} target${site.targets.length === 1 ? '' : 's'}`));
    button.addEventListener('click', () => select(site.id));
    row.append(button); elements.sites.append(row);
  }
  elements.empty.hidden = sites.length > 0;
  elements.empty.textContent = !snapshot.graph ? 'Refresh to load Koin definitions and lookups.'
    : index.sites.length ? 'No sites match this search.' : 'No resolved Koin definitions or lookups in the selected sources.';
  renderDetails(index);
  elements['diagnostic-count'].textContent = `(${index.diagnostics.length})`;
  elements.diagnostics.replaceChildren();
  if (!index.diagnostics.length) elements.diagnostics.append(node('p', 'muted', snapshot.graph ? 'No diagnostics.' : 'No index yet.'));
  for (const diagnostic of index.diagnostics) {
    const row = node('div', 'diagnostic');
    row.append(node('p', '', diagnostic.message));
    if (diagnostic.location) row.append(sourceButton(diagnostic.location));
    elements.diagnostics.append(row);
  }
}

elements.refresh.addEventListener('click', () => {
  snapshot = { ...snapshot, status: 'loading', stale: true, message: 'Indexing saved files…' };
  render(); post({ op: 'refresh' });
});
elements.search.addEventListener('input', render);
elements.kind.addEventListener('change', render);
elements.clear.addEventListener('click', () => { elements.search.value = ''; render(); elements.search.focus(); });
elements.setup.addEventListener('click', () => { setupBusy = true; render(); post({ op: 'setup' }); });
elements['copy-setup'].addEventListener('click', async () => {
  try {
    if (!snapshot.setup || !navigator.clipboard?.writeText) throw new Error('Select and copy the command above.');
    await navigator.clipboard.writeText(snapshot.setup.command);
    elements['setup-notice'].textContent = 'Command copied.';
  } catch (error) {
    elements['setup-notice'].textContent = error instanceof Error ? error.message : String(error);
  }
});

if (typeof bridge?.onMessage === 'function' && typeof bridge?.postMessage === 'function') {
  bridge.onMessage(raw => {
    let message;
    try { message = typeof raw === 'string' ? JSON.parse(raw) : raw; } catch { return; }
    if (message?.clientId === clientId && (message.op === 'setup' || message.op === 'status' && message.state === 'error')) setupBusy = false;
    const next = receiveMessage(snapshot, message, clientId);
    if (next !== snapshot) { snapshot = next; render(); }
  });
  post({ op: 'ready' });
} else {
  snapshot = { ...snapshot, status: 'error', message: 'Open Koin Dependencies in OpenIDEA to connect to your project.' };
}
render();
