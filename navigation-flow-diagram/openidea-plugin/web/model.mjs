// Pure graph and snapshot helpers. The browser and Node tests share this code.
const kinds = new Set(['NAVIGATION', 'CONTAINMENT', 'BACK']);
const compare = (a, b) => a === b ? 0 : a == null ? -1 : b == null ? 1 : a < b ? -1 : 1;
const text = value => typeof value === 'string' ? value : '';
const endpoint = value => typeof value === 'string' && value.length ? value : null;
const array = value => Array.isArray(value) ? value : [];

export function validLocation(value) {
  return value !== null && typeof value === 'object'
    && typeof value.path === 'string' && value.path.length > 0 && !value.path.includes('\0')
    && Number.isSafeInteger(value.offset) && value.offset >= 0
    && Number.isSafeInteger(value.line) && value.line >= 1
    && Number.isSafeInteger(value.column) && value.column >= 1;
}

function location(value) {
  return validLocation(value)
    ? { path: value.path, offset: value.offset, line: value.line, column: value.column }
    : null;
}

function locationOrder(a, b) {
  if (!a || !b) return compare(a, b);
  return compare(a.path, b.path) || compare(a.offset, b.offset)
    || compare(a.line, b.line) || compare(a.column, b.column);
}

export function displayLocation(value) {
  return validLocation(value)
    ? `${value.path}:${value.line}:${value.column} (offset ${value.offset})`
    : 'Source location unavailable';
}

export function shortName(name) {
  return name.slice(name.lastIndexOf('.') + 1);
}

export function sourceLabel(value, project = '') {
  if (!validLocation(value)) return 'Source unavailable';
  // Display only: never normalize or reinterpret the path sent to the host.
  const prefix = project.replace(/[/\\]+$/, '');
  const path = prefix && (value.path.startsWith(`${prefix}/`) || value.path.startsWith(`${prefix}\\`))
    ? value.path.slice(prefix.length + 1) : value.path;
  return `${path}:${value.line}:${value.column}`;
}

export function buildGraph(raw = {}) {
  if (!raw || typeof raw !== 'object') raw = {};
  const configurations = array(raw.configurations).filter(item => endpoint(item?.name)).map(item => ({
    name: item.name, declaration: location(item.declaration),
  })).sort((a, b) => compare(a.name, b.name) || locationOrder(a.declaration, b.declaration));
  const views = array(raw.views).filter(item => endpoint(item?.configName) && endpoint(item?.viewName)).map(item => ({
    configName: item.configName, viewName: item.viewName,
    declaration: location(item.declaration), registration: location(item.registration),
  })).sort((a, b) => compare(a.configName, b.configName) || compare(a.viewName, b.viewName)
    || locationOrder(a.declaration, b.declaration) || locationOrder(a.registration, b.registration));
  const transitions = array(raw.transitions).filter(item => item && kinds.has(item.kind)).map(item => ({
    sourceConfig: endpoint(item.sourceConfig), targetConfig: endpoint(item.targetConfig),
    operation: text(item.operation), kind: item.kind, location: location(item.location),
  })).sort((a, b) => locationOrder(a.location, b.location) || compare(a.kind, b.kind)
    || compare(a.operation, b.operation) || compare(a.sourceConfig, b.sourceConfig)
    || compare(a.targetConfig, b.targetConfig));
  const diagnostics = array(raw.diagnostics).filter(item => item && typeof item.message === 'string').map(item => ({
    location: location(item.location), message: item.message,
  })).sort((a, b) => locationOrder(a.location, b.location) || compare(a.message, b.message));

  const names = new Set(configurations.map(item => item.name));
  views.forEach(item => names.add(item.configName));
  transitions.forEach(item => {
    if (item.sourceConfig !== null) names.add(item.sourceConfig);
    // Back destinations are runtime state, even if an analyzer supplies a name.
    if (item.kind !== 'BACK' && item.targetConfig !== null) names.add(item.targetConfig);
  });
  const nodes = [...names].sort(compare).map((name, index) => ({
    id: `n${index}`, name,
    declarations: configurations.filter(item => item.name === name).map(item => item.declaration),
    views: views.filter(item => item.configName === name),
  }));
  return { configurations, views, transitions, diagnostics, nodes };
}

export function isDrawable(transition, names) {
  return transition.kind !== 'BACK' && transition.sourceConfig !== null && transition.targetConfig !== null
    && (!names || (names.has(transition.sourceConfig) && names.has(transition.targetConfig)));
}

export function filterGraph(graph, query = '') {
  const needle = query.trim().toLowerCase();
  if (!needle) return { ...graph, matchedNames: new Set(), query: '' };
  const matchedNames = new Set(graph.nodes.filter(node => [node.name,
    ...node.declarations.map(item => item?.path ?? ''),
    ...node.views.flatMap(item => [item.viewName, item.declaration?.path ?? '', item.registration?.path ?? '']),
  ].some(value => value.toLowerCase().includes(needle))).map(node => node.name));
  const included = new Set(matchedNames);
  // One hop only: expanding the growing set would turn a filter into the whole graph.
  graph.transitions.filter(item => isDrawable(item)).forEach(item => {
    if (matchedNames.has(item.sourceConfig) || matchedNames.has(item.targetConfig)) {
      included.add(item.sourceConfig);
      included.add(item.targetConfig);
    }
  });
  const transitions = graph.transitions.filter(item => {
    if (isDrawable(item)) return included.has(item.sourceConfig) && included.has(item.targetConfig);
    if (item.kind === 'BACK') return item.sourceConfig === null || included.has(item.sourceConfig);
    // Fully unresolved calls remain visible; no screen can safely own them.
    return (item.sourceConfig === null && item.targetConfig === null)
      || included.has(item.sourceConfig) || included.has(item.targetConfig);
  });
  return {
    configurations: graph.configurations.filter(item => included.has(item.name)),
    views: graph.views.filter(item => included.has(item.configName)),
    transitions, diagnostics: graph.diagnostics,
    nodes: graph.nodes.filter(node => included.has(node.name)), matchedNames, query: query.trim(),
  };
}

export function transitionDescription(item, arrow = ' → ') {
  const destination = item.kind === 'BACK' ? 'runtime back destination' : item.targetConfig ?? 'unresolved destination';
  return `${item.kind}: ${item.sourceConfig ?? 'unresolved source'}${arrow}${destination} via ${item.operation}`;
}

// Match GraphRenderer.kt exactly: Mermaid numeric entities are not HTML entities.
export function mermaidText(value) {
  let output = '';
  for (const char of value) {
    const code = char.codePointAt(0);
    output += char === '\n' ? '<br/>'
      : code < 32 || code === 0x2028 || code === 0x2029 || '"#<>&|\\`%'.includes(char)
        ? `#${code};` : char;
  }
  return output;
}

export function commentText(value) {
  let output = '';
  for (const char of value) {
    const code = char.codePointAt(0);
    output += code < 32 || char === '%' || code === 0x2028 || code === 0x2029
      ? `\\u${code.toString(16).padStart(4, '0')}` : char;
  }
  return output;
}

export function toMermaid(graph) {
  const lines = ['flowchart LR', '    %% Solid arrows: navigation; dashed arrows: child containment.'];
  const ids = new Map(graph.nodes.map(node => [node.name, node.id]));
  graph.nodes.forEach(node => {
    const labels = [node.name, ...new Set(node.views.map(item => item.viewName))];
    lines.push(`    ${node.id}["${labels.map(mermaidText).join('<br/>')}"]`);
  });
  const comment = value => lines.push(`    %% ${commentText(value)}`);
  graph.configurations.forEach(item => comment(`configuration ${item.name} @ ${displayLocation(item.declaration)}`));
  graph.views.forEach(item => {
    comment(`view ${item.viewName} for ${item.configName} @ ${displayLocation(item.declaration)}`);
    if (item.registration) comment(`registration ${item.viewName} for ${item.configName} @ ${displayLocation(item.registration)}`);
  });
  graph.transitions.forEach(item => {
    const source = ids.get(item.sourceConfig);
    const target = ids.get(item.targetConfig);
    if (!source || !target || item.kind === 'BACK') {
      comment(`${transitionDescription(item, ' -> ')} @ ${displayLocation(item.location)}`);
      return;
    }
    const arrow = item.kind === 'CONTAINMENT' ? '-.->' : '-->';
    lines.push(`    ${source} ${arrow}|"${mermaidText(`${item.operation} @ ${displayLocation(item.location)}`)}"| ${target}`);
  });
  graph.diagnostics.forEach(item => comment(`diagnostic: ${item.location ? `${displayLocation(item.location)}: ` : ''}${item.message}`));
  return `${lines.join('\n')}\n`;
}

/** Breadth-first layers keep cycles and disconnected components finite. */
export function layoutGraph(graph) {
  const names = new Set(graph.nodes.map(node => node.name));
  const transitions = graph.transitions.filter(item => isDrawable(item, names));
  const incoming = new Set(transitions.map(item => item.targetConfig));
  const children = new Map(graph.nodes.map(node => [node.name, new Set()]));
  transitions.forEach(item => children.get(item.sourceConfig).add(item.targetConfig));
  const layers = new Map();
  const roots = [...graph.nodes.filter(node => !incoming.has(node.name)), ...graph.nodes];
  for (const root of roots) {
    if (layers.has(root.name)) continue;
    const queue = [[root.name, 0]];
    for (let index = 0; index < queue.length; index += 1) {
      const [name, layer] = queue[index];
      if (layers.has(name)) continue;
      layers.set(name, layer);
      [...children.get(name)].sort(compare).forEach(child => {
        if (!layers.has(child)) queue.push([child, layer + 1]);
      });
    }
  }
  const rows = new Map();
  const nodes = graph.nodes.map(node => {
    const layer = layers.get(node.name);
    const row = rows.get(layer) ?? 0;
    rows.set(layer, row + 1);
    return { ...node, x: 48 + layer * 430, y: 80 + row * 174, width: 270, height: 94 };
  });
  const byName = new Map(nodes.map(node => [node.name, node]));
  const pairs = new Map();
  transitions.forEach(item => {
    const key = JSON.stringify([item.sourceConfig, item.targetConfig]);
    pairs.set(key, (pairs.get(key) ?? 0) + 1);
  });
  const pairIndexes = new Map();
  const edges = transitions.map(transition => {
    const from = byName.get(transition.sourceConfig);
    const to = byName.get(transition.targetConfig);
    const key = JSON.stringify([transition.sourceConfig, transition.targetConfig]);
    const index = pairIndexes.get(key) ?? 0;
    pairIndexes.set(key, index + 1);
    const offset = (index - (pairs.get(key) - 1) / 2) * Math.min(18, 60 / pairs.get(key));
    let path, labelX, labelY;
    if (from === to) {
      const startX = from.x + 150;
      const endX = from.x + from.width;
      const endY = from.y + 30 + offset / 2;
      const reach = 40 + Math.min(index, 3) * 12;
      path = `M ${startX} ${from.y} C ${startX} ${from.y - reach}, ${endX + reach} ${from.y - reach}, ${endX + reach} ${endY} L ${endX} ${endY}`;
      labelX = startX + 32;
      labelY = from.y - reach / 2 - 8;
    } else if (from.x === to.x) {
      const x = from.x + from.width;
      const startY = from.y + from.height / 2 + offset;
      const endY = to.y + to.height / 2 + offset;
      const bend = x + 65 + Math.min(index, 3) * 12;
      path = `M ${x} ${startY} C ${bend} ${startY}, ${bend} ${endY}, ${x} ${endY}`;
      labelX = bend;
      labelY = (startY + endY) / 2;
    } else {
      const forward = to.x > from.x;
      const startX = forward ? from.x + from.width : from.x;
      const endX = forward ? to.x : to.x + to.width;
      const startY = from.y + from.height / 2 + offset;
      const endY = to.y + to.height / 2 + offset;
      const bend = Math.max(40, Math.abs(endX - startX) / 2) * (forward ? 1 : -1);
      path = `M ${startX} ${startY} C ${startX + bend} ${startY}, ${endX - bend} ${endY}, ${endX} ${endY}`;
      labelX = (startX + endX) / 2;
      labelY = (startY + endY) / 2 - 9;
    }
    return { transition, path, labelX, labelY };
  });
  return { nodes, edges,
    width: Math.max(560, ...nodes.map(node => node.x + node.width + 140)),
    height: Math.max(240, ...nodes.map(node => node.y + node.height + 70)),
  };
}

export function initialSnapshot() {
  return { graph: null, project: '', status: 'idle', stale: true,
    message: 'Save your files and Refresh. The analyzer is included; allow Java 17+ in plugin permissions.' };
}

/** Ignore other windows. A stale snapshot must never erase the refresh error. */
export function receiveMessage(current, message, clientId) {
  if (!message || typeof message !== 'object' || message.clientId !== clientId) return current;
  if (message.op === 'graph' && message.graph && typeof message.graph === 'object' && !Array.isArray(message.graph)) {
    const stale = message.stale !== false;
    const preserveStatus = stale && ['error', 'loading'].includes(current.status);
    return {
      graph: buildGraph(message.graph), project: text(message.project), stale,
      status: stale ? preserveStatus ? current.status : 'stale' : 'ready',
      message: stale ? preserveStatus ? current.message : 'Saved files changed. Save your changes, then Refresh.' : '',
    };
  }
  if (message.op === 'status' && ['idle', 'loading', 'error', 'stale'].includes(message.state)) {
    // A following stale notification is also allowed to retain a prior error.
    if (message.state === 'stale' && current.status === 'error') return { ...current, stale: true };
    return { ...current, status: message.state, stale: true, message: text(message.message) };
  }
  return current;
}

export function canOpenSources(snapshot) {
  return snapshot.graph !== null && snapshot.status === 'ready' && !snapshot.stale;
}
