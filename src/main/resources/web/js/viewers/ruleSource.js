// Adapter for displaying rule DSL as a Canvas markdown document.
// Token boundaries and comments follow ModelRuleDsl.tokenize.
export function ruleSourceRanges(raw) {
  const tokens = [];
  raw.split('\n').forEach((line, index) => {
    const code = line.split('#', 1)[0];
    for (const match of code.matchAll(/[^\s{},=]+|[{},=]/g)) tokens.push({ text: match[0], line: index + 1 });
  });
  const ranges = new Map();
  for (let i = 0; i + 2 < tokens.length; i++) {
    if (tokens[i].text !== 'rule' || tokens[i + 2].text !== '{') continue;
    const end = tokens.findIndex((token, j) => j > i + 2 && token.text === '}');
    if (end < 0) break;
    const id = tokens[i + 1].text;
    ranges.set(id, { start: tokens[i].line, end: tokens[end].line });
    i = end;
  }
  return ranges;
}

export function transform(raw, lang) {
  if (lang !== 'model-rules') return raw;
  const ranges = ruleSourceRanges(raw);
  // Mermaid identifiers are encoded because DSL rule names may contain punctuation.
  // The source map retains the exact rule ID for navigation.
  const lines = [...ranges.keys()].map(id => `  r${Array.from(new TextEncoder().encode(id), b => b.toString(16).padStart(2, '0')).join('')}["${id.replace(/&/g, '#38;').replace(/"/g, '#quot;').replace(/</g, '#60;')}"]`);
  return '```mermaid\nflowchart TD\n' + lines.join('\n') + '\n```';
}

export function mermaidRuleKey(id) {
  return 'r' + Array.from(new TextEncoder().encode(id), b => b.toString(16).padStart(2, '0')).join('');
}
