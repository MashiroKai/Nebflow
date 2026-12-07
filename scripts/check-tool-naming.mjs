#!/usr/bin/env node
// check-tool-naming.mjs — Scala PascalCase tool naming gate (ratchet baseline).
//
// Author ruling (2026-12-07):
//   All Stand built-in tools, Ask/GitViz tools, and self-built MCP tools MUST
//   use Scala PascalCase (`^[A-Z][A-Za-z0-9]*$`), matching existing Scala
//   tools (`Read`, `Write`, `Mail`, `AskUserQuestion`, `GenerateImage`, etc.).
//   New `snake_case` or `kebab-case` tool names are forbidden.
//   Historical legacy non-PascalCase tools are frozen in
//   `scripts/tool-naming-exemptions.json` (shrink-only: stale exemptions fail).
//
// Usage:
//   node scripts/check-tool-naming.mjs
//
// Exit codes:
//   0 = pass (0 unexempted violations, 0 stale exemptions)
//   1 = unexempted non-PascalCase tool name or stale exemption
//   2 = missing/corrupt exemptions file

import { existsSync, readFileSync, readdirSync } from 'node:fs';
import { join, relative, sep } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = fileURLToPath(new URL('..', import.meta.url));
const EXEMPT_PATH = join(ROOT, 'scripts', 'tool-naming-exemptions.json');
const PASCAL_CASE_RE = /^[A-Z][A-Za-z0-9]*$/;

function toPosix(p) {
  return p.split(sep).join('/');
}

function walkFiles(dir, predicate, acc = []) {
  if (!existsSync(dir)) return acc;
  for (const entry of readdirSync(dir, { withFileTypes: true })) {
    const full = join(dir, entry.name);
    if (entry.isDirectory()) {
      if (entry.name === 'node_modules' || entry.name === 'target' || entry.name === '.git' || entry.name === '__pycache__') {
        continue;
      }
      walkFiles(full, predicate, acc);
    } else if (predicate(full, entry.name)) {
      acc.push(full);
    }
  }
  return acc;
}

function stripScalaComments(text) {
  const out = [];
  const n = text.length;
  let i = 0;
  while (i < n) {
    const c = text[i];
    if (c === '/' && text[i + 1] === '/') {
      const j = text.indexOf('\n', i);
      const e = j < 0 ? n : j;
      out.push(' '.repeat(e - i));
      i = e;
    } else if (c === '/' && text[i + 1] === '*') {
      let depth = 1;
      let j = i + 2;
      while (j < n && depth > 0) {
        if (text.startsWith('/*', j)) { depth += 1; j += 2; }
        else if (text.startsWith('*/', j)) { depth -= 1; j += 2; }
        else j += 1;
      }
      out.push(text.slice(i, j).replace(/[^\n]/g, ' '));
      i = j;
    } else if (text.startsWith('"""', i)) {
      let j = text.indexOf('"""', i + 3);
      j = j < 0 ? n : j + 3;
      out.push(text.slice(i, j));
      i = j;
    } else if (c === '"') {
      let j = i + 1;
      while (j < n) {
        if (text[j] === '\\') { j += 2; continue; }
        if (text[j] === '"' || text[j] === '\n') { j += 1; break; }
        j += 1;
      }
      out.push(text.slice(i, j));
      i = j;
    } else {
      out.push(c);
      i += 1;
    }
  }
  return out.join('');
}

function lineNumberAt(text, index) {
  let line = 1;
  for (let i = 0; i < index; i += 1) {
    if (text[i] === '\n') line += 1;
  }
  return line;
}

function collectScalaTools() {
  const findings = [];
  const toolsDir = join(ROOT, 'src', 'main', 'scala', 'nebflow', 'core', 'tools');
  const scalaToolFiles = walkFiles(toolsDir, (_, name) => name.endsWith('.scala'));

  for (const file of scalaToolFiles) {
    const rel = toPosix(relative(ROOT, file));
    const raw = readFileSync(file, 'utf8');
    const code = stripScalaComments(raw);

    if (rel.endsWith('/registry.scala')) {
      // Match `"ToolName" -> ToolObj` entries in ToolRegistry maps
      const mapEntryRe = /"([A-Za-z0-9_-]+)"\s*->\s*[A-Za-z0-9_.]+/g;
      for (const m of code.matchAll(mapEntryRe)) {
        findings.push({
          name: m[1],
          scope: 'scala',
          file: rel,
          line: lineNumberAt(code, m.index ?? 0),
          source: 'ToolRegistry',
        });
      }
      continue;
    }

    // Match `val Name(: String)? = "..."`
    const valNameRe = /\b(?:override\s+|private(?:\[[^\]]+\])?\s+)*val\s+Name(?:\s*:\s*String)?\s*=\s*"([^"]+)"/g;
    for (const m of code.matchAll(valNameRe)) {
      findings.push({
        name: m[1],
        scope: 'scala',
        file: rel,
        line: lineNumberAt(code, m.index ?? 0),
        source: 'Tool.Name',
      });
    }

    // Match `(override)? (def|val) name(: String)? = "..."`
    const overrideNameRe = /\b(?:override\s+)?(?:def|val)\s+name(?:\s*:\s*String)?\s*=\s*"([^"]+)"/g;
    for (const m of code.matchAll(overrideNameRe)) {
      findings.push({
        name: m[1],
        scope: 'scala',
        file: rel,
        line: lineNumberAt(code, m.index ?? 0),
        source: 'Tool.name',
      });
    }
  }

  // Also scan AskSessions.scala exclusive/allowed tool sets
  const askSessionsFile = join(ROOT, 'src', 'main', 'scala', 'nebflow', 'core', 'ask', 'AskSessions.scala');
  if (existsSync(askSessionsFile)) {
    const rel = toPosix(relative(ROOT, askSessionsFile));
    const code = stripScalaComments(readFileSync(askSessionsFile, 'utf8'));
    const setBlockRe = /\b(?:AskExclusiveTools|GitVizAllowedTools)\s*:\s*Set\[String\]\s*=\s*Set\(([\s\S]*?)\)/g;
    for (const block of code.matchAll(setBlockRe)) {
      const body = block[1];
      const baseOffset = (block.index ?? 0) + block[0].indexOf(body);
      for (const strMatch of body.matchAll(/"([^"]+)"/g)) {
        findings.push({
          name: strMatch[1],
          scope: 'scala',
          file: rel,
          line: lineNumberAt(code, baseOffset + (strMatch.index ?? 0)),
          source: 'AskSessions',
        });
      }
    }
  }

  // Also scan SmallLlmMemoryExtractor.scala ToolDefinition(name = "...")
  const memExtractor = join(ROOT, 'src', 'main', 'scala', 'nebflow', 'llm', 'memory', 'SmallLlmMemoryExtractor.scala');
  if (existsSync(memExtractor)) {
    const rel = toPosix(relative(ROOT, memExtractor));
    const code = stripScalaComments(readFileSync(memExtractor, 'utf8'));
    const toolDefRe = /ToolDefinition\s*\(\s*(?:name\s*=\s*)?"([^"]+)"/g;
    for (const m of code.matchAll(toolDefRe)) {
      findings.push({
        name: m[1],
        scope: 'scala',
        file: rel,
        line: lineNumberAt(code, m.index ?? 0),
        source: 'ToolDefinition',
      });
    }
  }

  return findings;
}

function collectMcpTools() {
  const findings = [];
  const roots = [
    join(ROOT, 'plugins'),
    join(ROOT, 'src', 'main', 'resources', 'seed', 'plugins'),
  ];

  for (const rootDir of roots) {
    // 1. plugin.json (e.g. extensions.ptc.tools[].name)
    const pluginJsons = walkFiles(rootDir, (_, name) => name === 'plugin.json');
    for (const file of pluginJsons) {
      const rel = toPosix(relative(ROOT, file));
      const raw = readFileSync(file, 'utf8');
      let data;
      try {
        data = JSON.parse(raw);
      } catch {
        continue;
      }
      const ptcTools = data?.extensions?.ptc?.tools;
      if (Array.isArray(ptcTools)) {
        for (const t of ptcTools) {
          if (t && typeof t.name === 'string') {
            findings.push({
              name: t.name,
              scope: 'mcp',
              file: rel,
              line: 1,
              source: 'plugin.json(ptc.tools)',
            });
          }
        }
      }
    }

    // 2. Python MCP servers (*_mcp_server.py, *_server.py, ptc_tools_fs.py)
    const pyFiles = walkFiles(rootDir, (_, name) => name.endsWith('.py'));
    for (const file of pyFiles) {
      const rel = toPosix(relative(ROOT, file));
      const raw = readFileSync(file, 'utf8');

      // Single TOOL_NAME = "..."
      for (const m of raw.matchAll(/^\s*TOOL_NAME\s*=\s*["']([^"']+)["']/gm)) {
        findings.push({
          name: m[1],
          scope: 'mcp',
          file: rel,
          line: lineNumberAt(raw, m.index ?? 0),
          source: 'python(TOOL_NAME)',
        });
      }

      // TOOLS = [ { "name": "..." }, ... ]
      const toolsListMatch = raw.match(/\bTOOLS\s*=\s*\[([\s\S]*?)\n\]/);
      if (toolsListMatch) {
        const body = toolsListMatch[1];
        const baseOffset = (toolsListMatch.index ?? 0) + toolsListMatch[0].indexOf(body);
        for (const m of body.matchAll(/"name"\s*:\s*"([^"]+)"/g)) {
          findings.push({
            name: m[1],
            scope: 'mcp',
            file: rel,
            line: lineNumberAt(raw, baseOffset + (m.index ?? 0)),
            source: 'python(TOOLS[])',
          });
        }
      }

      // TOOLS = { "name": (fn, ...) } (ptc_tools_fs.py)
      const toolsDictMatch = raw.match(/\bTOOLS\s*=\s*\{([\s\S]*?)\n\}/);
      if (toolsDictMatch) {
        const body = toolsDictMatch[1];
        const baseOffset = (toolsDictMatch.index ?? 0) + toolsDictMatch[0].indexOf(body);
        for (const m of body.matchAll(/^\s*"([A-Za-z0-9_-]+)"\s*:\s*\(/gm)) {
          findings.push({
            name: m[1],
            scope: 'mcp',
            file: rel,
            line: lineNumberAt(raw, baseOffset + (m.index ?? 0)),
            source: 'python(TOOLS{})',
          });
        }
      }
    }

    // 3. TypeScript/JS MCP tool maps (e.g. ptc_tools_fs.ts)
    const tsFiles = walkFiles(rootDir, (_, name) => name.endsWith('.ts') || name.endsWith('.mjs'));
    for (const file of tsFiles) {
      const rel = toPosix(relative(ROOT, file));
      const raw = readFileSync(file, 'utf8');
      const toolsObjMatch = raw.match(/\bconst\s+TOOLS\b[^\n]*=\s*\{\r?\n([\s\S]*?)\r?\n\};/);
      if (toolsObjMatch) {
        const body = toolsObjMatch[1];
        const baseOffset = (toolsObjMatch.index ?? 0) + toolsObjMatch[0].indexOf(body);
        for (const m of body.matchAll(/^  ([A-Za-z0-9_-]+)\s*:\s*\{/gm)) {
          findings.push({
            name: m[1],
            scope: 'mcp',
            file: rel,
            line: lineNumberAt(raw, baseOffset + (m.index ?? 0)),
            source: 'ts(TOOLS{})',
          });
        }
      }
    }
  }

  return findings;
}

function main() {
  if (!existsSync(EXEMPT_PATH)) {
    console.error(`[FAIL] Missing exemptions file: ${toPosix(relative(ROOT, EXEMPT_PATH))}`);
    process.exit(2);
  }

  let exemptDoc;
  try {
    exemptDoc = JSON.parse(readFileSync(EXEMPT_PATH, 'utf8'));
  } catch (err) {
    console.error(`[FAIL] Corrupt exemptions JSON: ${err.message}`);
    process.exit(2);
  }

  if (!Array.isArray(exemptDoc?.exemptions)) {
    console.error('[FAIL] Exemptions JSON must contain an "exemptions" array.');
    process.exit(2);
  }

  const allTools = [...collectScalaTools(), ...collectMcpTools()];

  // Deduplicate by (scope, file, name)
  const uniqueMap = new Map();
  for (const t of allTools) {
    const key = `${t.scope}::${t.file}::${t.name}`;
    if (!uniqueMap.has(key)) uniqueMap.set(key, t);
  }
  const uniqueTools = [...uniqueMap.values()];

  const exemptMap = new Map();
  for (const ex of exemptDoc.exemptions) {
    if (!ex || typeof ex.name !== 'string' || typeof ex.scope !== 'string' || typeof ex.file !== 'string') {
      console.error(`[FAIL] Malformed exemption entry: ${JSON.stringify(ex)}`);
      process.exit(2);
    }
    if (PASCAL_CASE_RE.test(ex.name)) {
      console.error(`[FAIL] Exemption entry "${ex.name}" (${ex.file}) already matches PascalCase — remove it.`);
      process.exit(1);
    }
    const key = `${ex.scope}::${ex.file}::${ex.name}`;
    exemptMap.set(key, ex);
  }

  const pascalTools = [];
  const exemptedNonPascal = [];
  const newViolations = [];
  const matchedExemptKeys = new Set();

  for (const t of uniqueTools) {
    if (PASCAL_CASE_RE.test(t.name)) {
      pascalTools.push(t);
    } else {
      const key = `${t.scope}::${t.file}::${t.name}`;
      if (exemptMap.has(key)) {
        exemptedNonPascal.push(t);
        matchedExemptKeys.add(key);
      } else {
        newViolations.push(t);
      }
    }
  }

  const staleExemptions = [];
  for (const [key, ex] of exemptMap.entries()) {
    if (!matchedExemptKeys.has(key)) {
      staleExemptions.push(ex);
    }
  }

  if (newViolations.length > 0 || staleExemptions.length > 0) {
    if (newViolations.length > 0) {
      console.error(`[FAIL] Found ${newViolations.length} unexempted non-PascalCase tool name(s) (must match ^[A-Z][A-Za-z0-9]*$):`);
      for (const v of newViolations) {
        console.error(`  - "${v.name}" (${v.scope}, ${v.source}) at ${v.file}:${v.line}`);
      }
    }
    if (staleExemptions.length > 0) {
      console.error(`[FAIL] Found ${staleExemptions.length} stale exemption(s) in scripts/tool-naming-exemptions.json (shrink-only baseline):`);
      for (const s of staleExemptions) {
        console.error(`  - "${s.name}" (${s.scope}) at ${s.file}`);
      }
    }
    process.exit(1);
  }

  const distinctPascalNames = new Set(pascalTools.map((t) => t.name)).size;
  const distinctExemptNames = new Set(exemptedNonPascal.map((t) => t.name)).size;
  console.log(
    `[OK] check-tool-naming: ${distinctPascalNames} PascalCase tool(s) (${pascalTools.length} declarations), ` +
    `${distinctExemptNames} frozen legacy exemption(s) (${exemptedNonPascal.length} declarations), 0 new violations.`,
  );
}

main();
