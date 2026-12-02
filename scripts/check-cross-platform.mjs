#!/usr/bin/env node
/**
 * 静态闸：跨平台兼容性检查（cross-platform-ci 批 2026-12-02，[QG-REQ-006]）。
 *
 * 规则：
 *   XP01_HARDCODED_MAC_JDK    共享脚本/源码/测试中禁止硬编码 `/Library/Java/JavaVirtualMachines/`。
 *   XP02_BARE_POSIX_UID       JS/MJS 中禁止未判 `process.platform` 裸用 `process.getuid()` / `process.getgid()`。
 *   XP03_BARE_POSIX_PY_MOD    Python 文件顶部禁止未防护裸导 `pwd` / `grp` / `fcntl` / `termios` / `pty`。
 *   XP04_SILENT_OS_TEST_SKIP  Scala 测试禁止用 `if (!...isWindows...) then` 静默跳过断言（须用 `assume`）。
 *   XP05_UNNORMALIZED_PATH_EQ `scripts/` 下禁止对 `relative(...)` 结果未归一化反斜杠直接与含 `/` 字面量比对。
 *
 * 存量债务登记于 `scripts/check-cross-platform.exemptions.json`（只减不增）；
 * 任何新增/未豁免违规或陈旧豁免（零命中）均判红（exit 1）。
 *
 * 用法：
 *   node scripts/check-cross-platform.mjs [--root <dir>] [--verbose] [--json] [--help]
 * 退出码：0 = 通过；1 = 发现违规或陈旧豁免；2 = 用法/配置错误。
 */

import { existsSync, readdirSync, readFileSync, statSync } from 'node:fs';
import { join, relative, sep } from 'node:path';
import { fileURLToPath } from 'node:url';

const EXEMPTIONS_REL = 'scripts/check-cross-platform.exemptions.json';
const SCAN_ROOTS = ['scripts', 'src/main', 'src/test', 'tests', 'tools'];
const SKIP_DIRS = new Set(['node_modules', '.git', 'target', '.stand', '.nebflow', 'dist', 'build']);
const SELF_FILES = new Set([
  'scripts/check-cross-platform.mjs',
  'scripts/check-cross-platform.exemptions.json',
  'scripts/tests/check-cross-platform.test.mjs'
]);

function usage(code) {
  const out = code === 0 ? console.log : console.error;
  out('Usage: node scripts/check-cross-platform.mjs [--root <dir>] [--verbose] [--json] [--help]');
  return code;
}

function parseArgs(argv) {
  let root = null;
  let verbose = false;
  let json = false;
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === '--help' || a === '-h') return { help: true };
    if (a === '--verbose' || a === '-v') verbose = true;
    else if (a === '--json') json = true;
    else if (a === '--root') {
      if (i + 1 >= argv.length) {
        console.error('cross-platform: --root requires a directory');
        process.exit(2);
      }
      root = argv[++i];
    } else {
      console.error(`cross-platform: unknown arg: ${a}`);
      process.exit(2);
    }
  }
  return { help: false, root, verbose, json };
}

function walkFiles(dir, exts, acc) {
  if (!existsSync(dir)) return acc;
  for (const name of readdirSync(dir)) {
    if (SKIP_DIRS.has(name)) continue;
    const full = join(dir, name);
    const st = statSync(full);
    if (st.isDirectory()) {
      walkFiles(full, exts, acc);
    } else if (exts.some((ext) => name.endsWith(ext))) {
      acc.push(full);
    }
  }
  return acc;
}

function toPosixRel(rootDir, fullPath) {
  return relative(rootDir, fullPath).split(sep).join('/');
}

function hasContextGuard(lines, idx, pattern) {
  const start = Math.max(0, idx - 5);
  const end = Math.min(lines.length - 1, idx + 2);
  for (let i = start; i <= end; i++) {
    if (pattern.test(lines[i])) return true;
  }
  return false;
}

function scanRepo(rootDir) {
  const findings = [];
  const files = [];
  for (const sub of SCAN_ROOTS) {
    walkFiles(join(rootDir, sub), ['.mjs', '.js', '.cjs', '.py', '.scala'], files);
  }

  for (const full of files) {
    const rel = toPosixRel(rootDir, full);
    if (SELF_FILES.has(rel)) continue;
    const raw = readFileSync(full, 'utf8');
    const lines = raw.split(/\r?\n/);

    for (let i = 0; i < lines.length; i++) {
      const line = lines[i];
      const lineNo = i + 1;

      // XP01: hardcoded macOS JDK path
      if (line.includes('/Library/Java/JavaVirtualMachines/') && !hasContextGuard(lines, i, /process\.platform\s*===?\s*['"]darwin['"]|sys\.platform\s*==\s*['"]darwin['"]/)) {
        findings.push({
          rule: 'XP01_HARDCODED_MAC_JDK',
          file: rel,
          line: lineNo,
          snippet: line.trim().slice(0, 120)
        });
      }

      // XP02: bare process.getuid() / process.getgid() in JS
      if ((rel.endsWith('.mjs') || rel.endsWith('.js') || rel.endsWith('.cjs')) &&
          /\bprocess\.(getuid|getgid)\s*\(/.test(line) &&
          !hasContextGuard(lines, i, /process\.platform|typeof\s+process\.(getuid|getgid)/)) {
        findings.push({
          rule: 'XP02_BARE_POSIX_UID',
          file: rel,
          line: lineNo,
          snippet: line.trim().slice(0, 120)
        });
      }

      // XP03: bare POSIX-only Python module import at top-level without try/platform guard
      if (rel.endsWith('.py') &&
          /^(import|from)\s+(pwd|grp|fcntl|termios|pty)\b/.test(line) &&
          !hasContextGuard(lines, i, /try:|sys\.platform|os\.name/)) {
        findings.push({
          rule: 'XP03_BARE_POSIX_PY_MOD',
          file: rel,
          line: lineNo,
          snippet: line.trim().slice(0, 120)
        });
      }

      // XP04: silent if (!isWindows) in Scala tests
      if (rel.startsWith('src/test/') && rel.endsWith('.scala') &&
          /\bif\s*\(?\s*!(?:[\w.]+\.)?isWindows(?:\([^)]*\))?\s*\)?\s*then\b/.test(line) &&
          !/assume\s*\(/.test(line)) {
        findings.push({
          rule: 'XP04_SILENT_OS_TEST_SKIP',
          file: rel,
          line: lineNo,
          snippet: line.trim().slice(0, 120)
        });
      }

      // XP05: unnormalized relative(...) === 'a/b' in scripts/*.mjs
      if (rel.startsWith('scripts/') && rel.endsWith('.mjs') &&
          /\brelative\([^)]*\)\s*===?\s*['"][^'"]*\/[^'"]*['"]/.test(line) &&
          !/\.replace\(|split\(sep\)|posix/.test(line)) {
        findings.push({
          rule: 'XP05_UNNORMALIZED_PATH_EQ',
          file: rel,
          line: lineNo,
          snippet: line.trim().slice(0, 120)
        });
      }
    }
  }
  return findings;
}

function loadExemptions(rootDir) {
  const path = join(rootDir, EXEMPTIONS_REL);
  if (!existsSync(path)) return [];
  const parsed = JSON.parse(readFileSync(path, 'utf8'));
  return Array.isArray(parsed.exemptions) ? parsed.exemptions : [];
}

function main() {
  const args = parseArgs(process.argv.slice(2));
  if (args.help) process.exit(usage(0));
  const scriptDir = fileURLToPath(new URL('.', import.meta.url));
  const rootDir = args.root ? args.root : join(scriptDir, '..');

  const findings = scanRepo(rootDir);
  const exemptions = loadExemptions(rootDir);

  const countByKey = new Map();
  for (const f of findings) {
    const key = `${f.file}::${f.rule}`;
    countByKey.set(key, (countByKey.get(key) || 0) + 1);
  }

  const exemptMap = new Map();
  for (const ex of exemptions) {
    exemptMap.set(`${ex.file}::${ex.rule}`, ex);
  }

  const violations = [];
  const exemptedHits = [];
  const staleExemptions = [];

  for (const f of findings) {
    const key = `${f.file}::${f.rule}`;
    if (exemptMap.has(key)) {
      exemptedHits.push(f);
    } else {
      violations.push(f);
    }
  }

  for (const ex of exemptions) {
    const key = `${ex.file}::${ex.rule}`;
    const actual = countByKey.get(key) || 0;
    if (actual === 0) {
      staleExemptions.push(ex);
    } else if (typeof ex.maxCount === 'number' && actual > ex.maxCount) {
      violations.push({
        rule: ex.rule,
        file: ex.file,
        line: 0,
        snippet: `count ${actual} exceeds exempted maxCount ${ex.maxCount}`
      });
    }
  }

  if (args.json) {
    console.log(JSON.stringify({
      totalHits: findings.length,
      exemptedCount: exemptedHits.length,
      violationCount: violations.length,
      staleCount: staleExemptions.length,
      findings,
      violations,
      staleExemptions
    }, null, 2));
  } else {
    console.log(
      `cross-platform: total=${findings.length} exempted_debt=${exemptedHits.length} ` +
      `new_violations=${violations.length} stale_exemptions=${staleExemptions.length}`
    );
    if (args.verbose && exemptedHits.length > 0) {
      for (const f of exemptedHits) {
        console.log(`  [DEBT] ${f.rule} ${f.file}:${f.line} — ${f.snippet}`);
      }
    }
    for (const v of violations) {
      console.error(`FAIL [${v.rule}] ${v.file}:${v.line} — ${v.snippet}`);
    }
    for (const s of staleExemptions) {
      console.error(`FAIL [STALE_EXEMPTION] ${s.file} (${s.rule}) has 0 hits; remove from ${EXEMPTIONS_REL}`);
    }
  }

  process.exit(violations.length > 0 || staleExemptions.length > 0 ? 1 : 0);
}

main();
