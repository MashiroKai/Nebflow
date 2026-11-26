#!/usr/bin/env node
// Static migration aid, not a proof that arbitrary HTML is not Markdown.
import { parse } from 'acorn';
import { readFileSync, readdirSync } from 'node:fs';
import { resolve, relative, extname } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = resolve(fileURLToPath(new URL('..', import.meta.url)));
const args = process.argv.slice(2);
const report = args.includes('--report');
const rootIndex = args.indexOf('--root');
const web = rootIndex < 0 ? resolve(root, 'src/main/resources/web') : resolve(args[rootIndex + 1]);
// The eventual module does not exist yet: choose its path as part of migration, not an exemption now.
const findings = [];
function files(dir) {
  return readdirSync(dir, { withFileTypes: true }).flatMap(e => {
    const p = resolve(dir, e.name);
    if (e.isDirectory()) return e.name === 'vendor' ? [] : files(p);
    return e.isFile() && extname(e.name) === '.js' ? [p] : [];
  });
}
function scan(file) {
  const source = readFileSync(file, 'utf8');
  let tree;
  try { tree = parse(source, { ecmaVersion: 'latest', sourceType: 'module', locations: true, allowHashBang: true }); }
  catch (e) { findings.push({ file: relative(web, file), line: e.loc?.line || 1, column: (e.loc?.column || 0) + 1, rule: 'parse-error', classification: 'unknown', reason: e.message }); return; }
  const aliases = new Set(['marked', 'markdownit', 'markdownIt', 'remark', 'micromark']);
  const helpers = new Set(['renderMarkdownWithMath', 'expandImageEmbeds', 'mdInline']);
  function name(n) { return n?.type === 'Identifier' ? n.name : n?.type === 'Literal' ? String(n.value) : ''; }
  function visit(n, fn) {
    if (!n || typeof n !== 'object') return;
    if (typeof n.type === 'string') fn(n);
    for (const [key, value] of Object.entries(n)) {
      if (key === 'loc') continue;
      if (Array.isArray(value)) value.forEach(v => visit(v, fn));
      else if (value && typeof value === 'object') visit(value, fn);
    }
  }
  visit(tree, n => {
    if (n.type === 'ImportDeclaration') {
      const parser = /(?:^|\/)(?:marked|markdown-it|remark|micromark)(?:\/|$)/i.test(n.source.value);
      for (const s of n.specifiers) {
        if (parser || helpers.has(name(s.imported))) aliases.add(s.local.name);
      }
      if (parser) add(n, 'parser-import');
    }
  });
  // Propagate aliases through declarations and assignment, including dynamic-import destructuring.
  for (let i = 0; i < 4; i++) visit(tree, n => {
    if (n.type !== 'VariableDeclarator' && n.type !== 'AssignmentExpression') return;
    const lhs = n.type === 'VariableDeclarator' ? n.id : n.left;
    const rhs = n.type === 'VariableDeclarator' ? n.init : n.right;
    if (lhs?.type === 'Identifier' && (aliases.has(name(rhs)) || helpers.has(name(rhs)))) aliases.add(lhs.name);
    if (lhs?.type === 'ObjectPattern') for (const p of lhs.properties) {
      if (helpers.has(name(p.key)) || aliases.has(name(p.key))) aliases.add(name(p.value));
    }
  });
  function add(n, rule) {
    const path = relative(web, file);
    const snippet = source.slice(n.start, n.end).replace(/\s+/g, ' ').slice(0, 120);
    let classification = 'unknown';
    let reason = 'heuristic requires manual review';
    if (rule === 'markdown-call' || rule === 'parser-import') {
      classification = 'violation'; reason = 'legacy Markdown entry or parser import outside the future unified module';
    } else if (rule === 'parser-member-call' && /^(?:window\.)?marked\b/.test(snippet)) {
      classification = 'violation'; reason = 'marked parser access outside the future unified module';
    } else if (rule === 'parser-member-call' && path === 'js/friendsApi.js' && /^(?:body\.)?remark\.trim\(/.test(snippet)) {
      classification = 'exempt'; reason = 'remark is an ordinary text field, not the remark parser';
    } else if (rule === 'markdown-html-candidate' && path === 'js/agentFileViewer.js' && n.loc.start.line === 23) {
      classification = 'exempt'; reason = 'static editor heading and escaped textarea content, not Markdown rendering';
    }
    findings.push({ file: path, line: n.loc.start.line, column: n.loc.start.column + 1, rule, classification, reason });
  }
  visit(tree, n => {
    if (n.type === 'CallExpression') {
      const c = n.callee;
      if (c.type === 'Identifier' && (aliases.has(c.name) || helpers.has(c.name))) add(n, 'markdown-call');
      if (c.type === 'MemberExpression') {
        const obj = c.object;
        const objectName = name(obj) || (obj?.type === 'MemberExpression' ? name(obj.property) : '');
        if (aliases.has(objectName)) add(n, 'parser-member-call');
        else if (helpers.has(name(c.property))) add(n, 'markdown-call');
      }
    }
    if ((n.type === 'Literal' && typeof n.value === 'string') || n.type === 'TemplateElement') {
      const value = n.type === 'Literal' ? n.value : n.value.raw;
      if (/<\/?(?:strong|em|h[1-6]|blockquote)\b/i.test(value) && /(?:markdown|\bmd\b|\.replace\s*\()/i.test(source.slice(Math.max(0, n.start - 300), Math.min(source.length, n.end + 100)))) add(n, 'markdown-html-candidate');
    }
  });
}
for (const f of files(web)) scan(f);
// Distinct expressions on the same line remain separate; identical AST hits are removed.
const unique = [...new Map(findings.map(f => [`${f.file}:${f.line}:${f.column}:${f.rule}`, f])).values()];
unique.sort((a, b) => a.file.localeCompare(b.file) || a.line - b.line || a.column - b.column || a.rule.localeCompare(b.rule));
for (const f of unique) console.log(`${f.file}:${f.line}:${f.column}: ${f.rule} [${f.classification}] ${f.reason}`);
const counts = Object.fromEntries(['violation', 'exempt', 'unknown'].map(k => [k, unique.filter(f => f.classification === k).length]));
console.log(`Markdown contract: ${unique.length} candidates; violation=${counts.violation}, exempt=${counts.exempt}, unknown=${counts.unknown}`);
if ((counts.violation || counts.unknown) && !report) process.exitCode = 1;
