const kinds = new Set(['DEFINITION', 'LOOKUP']);
const qualifiers = new Set(['NONE', 'ANY', 'NAMED', 'RANDOM', 'DYNAMIC']);
const list = value => Array.isArray(value) ? value : [];
const text = value => typeof value === 'string' ? value : '';
const order = (a, b) => a === b ? 0 : a < b ? -1 : 1;

export function validLocation(value) {
  return !!value && typeof value.path === 'string' && value.path.length > 0
    && !/[\\:\0]/.test(value.path) && value.path.split('/').every(part => part && part !== '.' && part !== '..')
    && Number.isSafeInteger(value.offset) && value.offset >= 0
    && Number.isSafeInteger(value.line) && value.line > 0
    && Number.isSafeInteger(value.column) && value.column > 0;
}

const locationOrder = (a, b) => order(a.path, b.path) || a.offset - b.offset;
export const sourceLabel = location => validLocation(location)
  ? `${location.path}:${location.line}:${location.column}` : 'Source unavailable';

export function qualifierLabel(qualifier) {
  switch (qualifier?.kind) {
    case 'NAMED': return `Named: ${qualifier.value ?? ''}`;
    case 'ANY': return 'Any qualifier';
    case 'RANDOM': return 'Random qualifier';
    case 'DYNAMIC': return 'Dynamic qualifier';
    default: return 'Unqualified';
  }
}

export function buildIndex(raw = {}) {
  const seen = new Set();
  const sites = list(raw?.sites).filter(site => {
    if (!site || !kinds.has(site.kind) || !qualifiers.has(site.qualifier?.kind)
      || !validLocation(site.location) || site.id !== `${site.location.path}:${site.location.offset}`
      || seen.has(site.id) || typeof site.operation !== 'string') return false;
    seen.add(site.id);
    return true;
  }).map(site => ({
    id: site.id, kind: site.kind, operation: site.operation, displayType: text(site.displayType),
    types: list(site.types).filter(type => typeof type === 'string'), label: text(site.label),
    qualifier: { kind: site.qualifier.kind, value: text(site.qualifier.value) },
    location: { ...site.location }, targets: [...new Set(list(site.targets).filter(id => typeof id === 'string'))],
  })).sort((a, b) => locationOrder(a.location, b.location));
  const byId = new Map(sites.map(site => [site.id, site]));
  for (const site of sites) site.targets = site.targets.filter(id => byId.has(id) && byId.get(id).kind !== site.kind);
  const diagnostics = list(raw?.diagnostics).filter(item => typeof item?.message === 'string').map(item => ({
    message: item.message, location: validLocation(item.location) ? { ...item.location } : null,
  }));
  return { sites, byId, diagnostics };
}

export function filterSites(index, query = '', kind = 'ALL') {
  const needle = query.trim().toLowerCase();
  return index.sites.filter(site => (kind === 'ALL' || site.kind === kind)
    && (!needle || [site.displayType, site.operation, site.label, site.location.path,
      qualifierLabel(site.qualifier), site.qualifier.value, ...site.types]
      .some(value => value.toLowerCase().includes(needle))));
}

export function navigationTargets(index, id) {
  return (index.byId.get(id)?.targets ?? []).map(target => index.byId.get(target)).filter(Boolean);
}

export function initialSnapshot() {
  return { graph: null, project: '', status: 'idle', stale: true, setup: null,
    message: 'Save your files and Refresh to index Koin dependencies. The analyzer is included; Java 17+ is required.' };
}

export function receiveMessage(current, message, clientId) {
  if (!message || typeof message !== 'object' || message.clientId !== clientId) return current;
  if (message.op === 'setup' && typeof message.command === 'string' && message.command.length) {
    return { ...current, setup: { command: message.command, shell: text(message.shell),
      message: text(message.message), scriptPath: text(message.scriptPath) } };
  }
  if (message.op === 'graph' && message.graph && typeof message.graph === 'object' && !Array.isArray(message.graph)) {
    const stale = message.stale !== false;
    const preserve = stale && ['loading', 'error'].includes(current.status);
    return { graph: buildIndex(message.graph), project: text(message.project), stale, setup: current.setup,
      status: stale ? preserve ? current.status : 'stale' : 'ready',
      message: stale ? preserve ? current.message : 'Sources changed. Save your files and Refresh before navigating.' : '' };
  }
  if (message.op === 'status' && ['idle', 'loading', 'error', 'stale'].includes(message.state)) {
    if (message.state === 'stale' && current.status === 'error') return { ...current, stale: true };
    return { ...current, status: message.state, stale: true, message: text(message.message) };
  }
  return current;
}

export const canNavigate = snapshot => !!snapshot.graph && snapshot.status === 'ready' && !snapshot.stale;
