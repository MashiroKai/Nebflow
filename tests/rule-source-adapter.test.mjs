import { test } from 'node:test';
import assert from 'node:assert/strict';
import { serializeRuleGraph, transform, mermaidNodeKey } from '../src/main/resources/web/js/viewers/ruleSource.js';

test('backend graph survives serialization, including duplicate rule names and edge types', () => {
  const graph = { nodes: [
    { id:'r1.when', kind:'when-time', label:'09:00–18:00', ruleId:'白天', srcLine:2 },
    { id:'r1.model', kind:'model', label:'provider/model', ruleId:'白天', srcLine:3 },
    { id:'r2.model', kind:'model', label:'other/model', ruleId:'白天', srcLine:5 },
  ], edges: [ { from:'r1.when', to:'r1.model', kind:'match' }, { from:'r1.model', to:'r2.model', kind:'overflow' } ] };
  const result = serializeRuleGraph(graph);
  const records = [...result.text.matchAll(/^  %% (node|edge) (.+)$/gm)].map(m => [m[1], JSON.parse(decodeURIComponent(m[2]))]);
  assert.deepEqual(records.filter(x => x[0] === 'node').map(x => x[1]), graph.nodes);
  assert.deepEqual(records.filter(x => x[0] === 'edge').map(x => x[1]), graph.edges);
  for (const n of graph.nodes) assert.equal(result.mapping.get(mermaidNodeKey(n.id)), n);
  assert.equal(result.mapping.size, graph.nodes.length);
  const expected = ['flowchart TD',
    ...graph.nodes.flatMap(n => [`  %% node ${encodeURIComponent(JSON.stringify(n))}`, `  ${mermaidNodeKey(n.id)}["${n.label}<br/>${n.ruleId} · L${n.srcLine}"]`]),
    ...graph.edges.flatMap(e => [`  %% edge ${encodeURIComponent(JSON.stringify(e))}`, `  ${mermaidNodeKey(e.from)} ${e.kind === 'overflow' ? '-.->' : '-->'} ${mermaidNodeKey(e.to)}`])].join('\n');
  assert.equal(result.text, expected);
  assert.equal(transform('# heading\n\n**text**', 'markdown', graph), '# heading\n\n**text**');
});
