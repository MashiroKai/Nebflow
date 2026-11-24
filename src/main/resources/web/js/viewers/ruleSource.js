// Canvas adapter: the backend graph is the sole source of diagram semantics.
export function mermaidNodeKey(id) {
  return 'n' + Array.from(new TextEncoder().encode(id), b => b.toString(16).padStart(2, '0')).join('');
}

export function serializeRuleGraph(graph) {
  const nodes = graph?.nodes || [];
  const edges = graph?.edges || [];
  const mapping = new Map();
  const quote = value => String(value).replace(/&/g, '#38;').replace(/"/g, '#quot;').replace(/</g, '#60;');
  const lines = ['flowchart TD'];
  for (const node of nodes) {
    const key = mermaidNodeKey(node.id);
    mapping.set(key, node);
    lines.push(`  %% node ${encodeURIComponent(JSON.stringify(node))}`);
    lines.push(`  ${key}["${quote(node.label)}<br/>${quote(node.ruleId)} · L${Number(node.srcLine) || 1}"]`);
  }
  for (const edge of edges) {
    lines.push(`  %% edge ${encodeURIComponent(JSON.stringify(edge))}`);
    lines.push(`  ${mermaidNodeKey(edge.from)} ${edge.kind === 'overflow' ? '-.->' : '-->'} ${mermaidNodeKey(edge.to)}`);
  }
  return { text: lines.join('\n'), mapping, edges: edges.map(edge => ({ ...edge })) };
}

export function transform(raw, lang, graph) {
  if (lang !== 'model-rules') return raw;
  const nodes = graph?.nodes || [];
  const edges = graph?.edges || [];
  const groups = new Map();
  for (const node of nodes) {
    const group = node.id.split('.')[0];
    if (!groups.has(group)) groups.set(group, []);
    groups.get(group).push(node);
  }
  const quote = text => String(text).replace(/&/g, '#38;').replace(/"/g, '#quot;').replace(/</g, '#60;');
  // Keep separators attached and pack short tokens together; dots in versions are not breaks.
  const wrapValue = value => {
    const parts = String(value).match(/[^/,]+(?:\/|,\s*)?|[,/]\s*/g) || [''];
    const result = [];
    let line = '';
    for (const part of parts) {
      if (line && (line + part).length > 18) { result.push(line.trim()); line = ''; }
      line += part;
    }
    if (line.trim()) result.push(line.trim());
    return result;
  };
  const priorityGroups = new Set(edges.filter(e => e.kind === 'priority').flatMap(e => [e.from.split('.')[0], e.to.split('.')[0]]));
  return [...groups].sort(([a], [b]) => Number(priorityGroups.has(b)) - Number(priorityGroups.has(a))).map(([group, entries]) => {
    const ids = new Set(entries.map(n => n.id));
    const lines = ['flowchart TD'];
    const keywords = { 'when-time': 'when time', 'when-weekday': 'weekday', level: 'level', slot: 'slot', call: 'call', model: 'model', concurrency: 'concurrency', overflow: 'overflow', unavailable: 'unavailable', freeze: 'freeze', switch: 'switch' };
    for (const node of entries) {
      const keyword = keywords[node.kind] || '';
      const label = wrapValue(node.label).map(quote).join('<br/>');
      lines.push(`  ${mermaidNodeKey(node.id)}["${keyword ? quote(keyword) + '<br/>' : ''}${label}<br/>L${node.srcLine}"]`);
    }
    edges.forEach((edge, index) => {
      const from = ids.has(edge.from), to = ids.has(edge.to);
      if (from && to) lines.push(`  ${mermaidNodeKey(edge.from)} ${edge.kind === 'overflow' ? '-.->' : '-->'} ${mermaidNodeKey(edge.to)}`);
      else if (from || to) {
        const other = nodes.find(n => n.id === (from ? edge.to : edge.from));
        const port = `port${index}${from ? 'out' : 'in'}`;
        lines.push(`  ${port}["${from ? '→ 下一优先级' : '↑ 来自'} ${quote(other?.label || '')} · ${quote(other?.ruleId || '')}"]`);
        lines.push(from ? `  ${mermaidNodeKey(edge.from)} --> ${port}` : `  ${port} --> ${mermaidNodeKey(edge.to)}`);
      }
    });
    return `### ${quote(entries[0].ruleId)}\n\n\`\`\`mermaid\n${lines.join('\n')}\n\`\`\``;
  }).join('\n\n');
}
