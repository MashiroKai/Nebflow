#!/usr/bin/env node
/**
 * 静态闸：Windows 计划任务与无窗受控出口检查（no-console-window 批 2026-12-02）。
 *
 * 规则：
 *   1. `src/main/scala/` 下任何 Windows 计划任务 XML 模板（`schemas.microsoft.com/windows/2004/02/mit/task`）
 *      或 `schtasks /create` 登记点，必须经由 `nebflow.shared.WindowlessTaskAction`（`wrapTaskAction`）；
 *      禁止绕过受控出口直写交互式 `powershell.exe` / `cmd.exe` / `java.exe`。
 *   2. 计划任务 `<LogonType>` 禁止改为 `S4U` 或 `Password`（必须保留 `InteractiveToken` 交互会话）。
 *   3. 禁止用 `scala.sys.process..!!` 解码 `schtasks` 输出（中文 Windows GBK 下会抛 `MalformedInputException`），
 *      必须经 `nebflow.shared.ChildProcOutput`（`runAndDecode` / `decodeChildOutput`）。
 *   4. 豁免清单（`scripts/check-windowless-win.exemptions.json`）只减不增；陈旧豁免（零命中）同判红。
 *
 * 用法：
 *   node scripts/check-windowless-win.mjs [--root <dir>] [--verbose]
 * 退出码：0 = 通过；1 = 发现违规或陈旧豁免；2 = 用法/配置错误。
 */

import { existsSync, readdirSync, readFileSync, statSync } from 'node:fs';
import { join, relative, sep } from 'node:path';
import { fileURLToPath } from 'node:url';

const EXIT_ANCHOR = 'src/main/scala/nebflow/shared/WindowlessTaskAction.scala';

function usage(code) {
  const out = code === 0 ? console.log : console.error;
  out('Usage: node scripts/check-windowless-win.mjs [--root <dir>] [--verbose] [--help]');
  return code;
}

function parseArgs(argv) {
  let root = null;
  let verbose = false;
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === '--help' || a === '-h') return { help: true };
    if (a === '--verbose' || a === '-v') verbose = true;
    else if (a === '--root') {
      if (i + 1 >= argv.length) {
        console.error('windowless-win: --root requires a directory');
        process.exit(2);
      }
      root = argv[++i];
    } else {
      console.error(`windowless-win: unknown arg: ${a}`);
      process.exit(2);
    }
  }
  return { help: false, root, verbose };
}

function walkScala(dir, acc) {
  for (const name of readdirSync(dir)) {
    const full = join(dir, name);
    const st = statSync(full);
    if (st.isDirectory()) walkScala(full, acc);
    else if (name.endsWith('.scala')) acc.push(full);
  }
  return acc;
}

/**
 * Strip Scala line comments and nested block comments
 * while preserving string literals and line numbers.
 */
function stripScalaComments(src) {
  const out = [];
  let i = 0;
  const n = src.length;
  while (i < n) {
    const c = src[i];
    const next = i + 1 < n ? src[i + 1] : '';
    if (c === '"' && next === '"' && src[i + 2] === '"') {
      out.push('"""');
      i += 3;
      while (i < n) {
        if (src[i] === '"' && src[i + 1] === '"' && src[i + 2] === '"') {
          out.push('"""');
          i += 3;
          break;
        }
        out.push(src[i]);
        i += 1;
      }
      continue;
    }
    if (c === '"') {
      out.push('"');
      i += 1;
      while (i < n) {
        const ch = src[i];
        out.push(ch);
        i += 1;
        if (ch === '\\' && i < n) {
          out.push(src[i]);
          i += 1;
        } else if (ch === '"' || ch === '\n') {
          break;
        }
      }
      continue;
    }
    if (c === '/' && next === '/') {
      while (i < n && src[i] !== '\n') {
        out.push(' ');
        i += 1;
      }
      continue;
    }
    if (c === '/' && next === '*') {
      let depth = 1;
      out.push('  ');
      i += 2;
      while (i < n && depth > 0) {
        if (src[i] === '/' && src[i + 1] === '*') {
          depth += 1;
          out.push('  ');
          i += 2;
        } else if (src[i] === '*' && src[i + 1] === '/') {
          depth -= 1;
          out.push('  ');
          i += 2;
        } else {
          out.push(src[i] === '\n' ? '\n' : ' ');
          i += 1;
        }
      }
      continue;
    }
    out.push(c);
    i += 1;
  }
  return out.join('');
}

function lineStartsOf(text) {
  const starts = [0];
  for (let i = 0; i < text.length; i++) {
    if (text[i] === '\n') starts.push(i + 1);
  }
  return starts;
}

function lineOf(starts, idx) {
  let lo = 0;
  let hi = starts.length - 1;
  while (lo < hi) {
    const mid = (lo + hi + 1) >> 1;
    if (starts[mid] <= idx) lo = mid;
    else hi = mid - 1;
  }
  return lo + 1;
}

function loadExemptions(exemptPath) {
  if (!existsSync(exemptPath)) {
    console.error(`windowless-win CONFIG ERROR: exemptions file missing: ${exemptPath}`);
    process.exit(2);
  }
  let raw;
  try {
    raw = JSON.parse(readFileSync(exemptPath, 'utf8'));
  } catch (e) {
    console.error(`windowless-win CONFIG ERROR: invalid JSON in ${exemptPath}: ${e.message}`);
    process.exit(2);
  }
  if (!raw || !Array.isArray(raw.entries)) {
    console.error(`windowless-win CONFIG ERROR: missing "entries" array in ${exemptPath}`);
    process.exit(2);
  }
  const map = new Map();
  for (const ent of raw.entries) {
    const bad = !ent || typeof ent.path !== 'string' || !ent.path
      || typeof ent.reason !== 'string' || !ent.reason
      || typeof ent.retirementCondition !== 'string' || !ent.retirementCondition;
    if (bad) {
      console.error(`windowless-win CONFIG ERROR: exemption requires path/reason/retirementCondition: ${JSON.stringify(ent)}`);
      process.exit(2);
    }
    const p = ent.path.split('\\').join('/');
    if (!p.startsWith('src/main/scala/') || !p.endsWith('.scala')) {
      console.error(`windowless-win CONFIG ERROR: exemption path must be under src/main/scala/*.scala: ${ent.path}`);
      process.exit(2);
    }
    if (map.has(p)) {
      console.error(`windowless-win CONFIG ERROR: duplicate exemption path: ${p}`);
      process.exit(2);
    }
    map.set(p, { reason: ent.reason, retirementCondition: ent.retirementCondition });
  }
  return map;
}

function scanFile(rel, content) {
  const findings = [];
  if (rel === EXIT_ANCHOR) return findings;

  const stripped = stripScalaComments(content);
  const starts = lineStartsOf(stripped);
  const hasExitRef = /WindowlessTaskAction\s*\.\s*wrapTaskAction\b/.test(stripped);

  // 1. Windows Scheduled Task XML template must route through WindowlessTaskAction.wrapTaskAction
  const taskXmlRe = /schemas\.microsoft\.com\/windows\/2004\/02\/mit\/task/g;
  let m;
  while ((m = taskXmlRe.exec(stripped)) !== null) {
    if (!hasExitRef) {
      findings.push({
        rel,
        line: lineOf(starts, m.index),
        rule: 'task-xml-bypass',
        detail: 'Windows task XML template does not route through WindowlessTaskAction.wrapTaskAction',
      });
    }
  }

  // 2. Non-interactive LogonType in task XML is forbidden (InteractiveToken required)
  const badLogonRe = /<LogonType>\s*(?:S4U|Password)\s*<\/LogonType>/gi;
  while ((m = badLogonRe.exec(stripped)) !== null) {
    findings.push({
      rel,
      line: lineOf(starts, m.index),
      rule: 'non-interactive-logon',
      detail: 'Windows task XML must keep LogonType InteractiveToken (S4U/Password forbidden)',
    });
  }

  // 3. schtasks /create caller must reside in a file using WindowlessTaskAction.wrapTaskAction
  const schtasksCreateRe = /"schtasks"[^;\n]{0,160}"\/create"/gi;
  while ((m = schtasksCreateRe.exec(stripped)) !== null) {
    if (!hasExitRef) {
      findings.push({
        rel,
        line: lineOf(starts, m.index),
        rule: 'schtasks-create-bypass',
        detail: 'schtasks /create invocation without WindowlessTaskAction.wrapTaskAction in file',
      });
    }
  }

  // 4. scala.sys.process..!! on schtasks throws MalformedInputException under OEM 936/GBK
  const unsafeSchtasksRe = /"schtasks"[^\n]{0,160}\.\s*!!(?![\w$])/g;
  while ((m = unsafeSchtasksRe.exec(stripped)) !== null) {
    findings.push({
      rel,
      line: lineOf(starts, m.index),
      rule: 'unsafe-schtasks-bangbang',
      detail: 'schtasks decoded via scala.sys.process..!! (use ChildProcOutput.runAndDecode)',
    });
  }

  return findings;
}

const args = parseArgs(process.argv.slice(2));
if (args.help) process.exit(usage(0));

const ROOT = args.root ?? fileURLToPath(new URL('..', import.meta.url));
const SRC = join(ROOT, 'src', 'main', 'scala');
const EXEMPT_PATH = join(ROOT, 'scripts', 'check-windowless-win.exemptions.json');
if (!existsSync(SRC)) {
  console.error(`windowless-win CONFIG ERROR: source tree missing: ${SRC}`);
  process.exit(2);
}

const exempt = loadExemptions(EXEMPT_PATH);
const files = walkScala(SRC, []).sort();
const allFindings = [];
for (const f of files) {
  const rel = relative(ROOT, f).split(sep).join('/');
  const findings = scanFile(rel, readFileSync(f, 'utf8'));
  allFindings.push(...findings);
}

const violations = allFindings.filter((h) => !exempt.has(h.rel));
const hitCountByPath = new Map();
for (const h of allFindings) hitCountByPath.set(h.rel, (hitCountByPath.get(h.rel) ?? 0) + 1);
const stale = [...exempt.entries()]
  .filter(([p]) => (hitCountByPath.get(p) ?? 0) === 0)
  .map(([p, ent]) => ({ path: p, ...ent }));

console.log(
  `windowless-win: ${files.length} scala file(s) scanned, ${allFindings.length} finding(s) ` +
  `(${allFindings.length - violations.length} exempted, ${violations.length} unexempted).`
);
if (args.verbose) {
  for (const h of allFindings) {
    console.log(`  ${h.rel}:${h.line} [${h.rule}] ${h.detail}`);
  }
}

if (violations.length === 0 && stale.length === 0) {
  console.log(`PASS: all Windows scheduled task actions route through WindowlessTaskAction (${exempt.size} exemption(s), 0 stale).`);
  process.exit(0);
}

console.error('windowless-win GATE FAILURES:');
for (const v of violations) {
  console.error(`  ${v.rel}:${v.line} [${v.rule}] ${v.detail}`);
}
for (const s of stale) {
  console.error(`  stale exemption ${s.path} — ${s.reason} (retire: ${s.retirementCondition})`);
}
process.exit(1);
