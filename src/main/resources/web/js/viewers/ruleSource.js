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
  return '```mermaid\n' + serializeRuleGraph(graph).text + '\n```';
}
