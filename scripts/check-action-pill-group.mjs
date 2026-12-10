#!/usr/bin/env node
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const DEFAULT_ROOT = path.resolve(__dirname, '..');

const REGISTERED_PILL_GROUP_CLASSES = [
  'ui-pill-group',
  'action-pill-group',
  'bot-topbar-pill',
  'header-actions-pill',
  'stand-fab-group',
  'canvas-zoom-bar',
  'ta-pill',
];

const EXEMPT_CONTAINER_PATTERNS = [
  /\bmodal-actions\b/,
  /\bmemory-modal-actions\b/,
  /\brules-modal-actions\b/,
  /\bcfg-modal-actions\b/,
  /\bmig-modal-actions\b/,
  /\bactivity-bar\b/,
  /\bmobile-dock\b/,
  /\bbg-row-actions\b/,
  /\bds-btn-row\b/,
  /\bdaemon-actions\b/,
  /\binput-bar\b/,
  /\bdropbox-input-bar\b/,
  /\bmail-toolbar\b/,
  /\bnf-findbar\b/,
  /\blt-toolbar\b/,
  /\bnf-dv-subbar-nav\b/,
  /\bepub-reader-nav\b/,
  /\bepub-anno-bar\b/,
  /\bnf-boot-card-actions\b/,
  /\bsocial-card-actions\b/,
];

function walkJsFiles(dir, out = []) {
  if (!fs.existsSync(dir)) return out;
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      walkJsFiles(full, out);
    } else if (entry.isFile() && /\.(?:js|mjs)$/.test(entry.name)) {
      out.push(full);
    }
  }
  return out;
}

function hasRegisteredPillClass(classAttr) {
  return REGISTERED_PILL_GROUP_CLASSES.some((cls) => new RegExp(`\\b${cls}\\b`).test(classAttr));
}

function isExemptContainer(classAttr) {
  return EXEMPT_CONTAINER_PATTERNS.some((re) => re.test(classAttr));
}

export function runActionPillGroupAudit(rootDir = DEFAULT_ROOT) {
  const errors = [];
  const webRoot = path.join(rootDir, 'src', 'main', 'resources', 'web');
  const specPath = path.join(rootDir, 'design-language', 'references', 'frontend', 'action-pill-group-spec.md');
  const uiKitCssPath = path.join(webRoot, 'css', 'ui-kit.css');
  const glassCssPath = path.join(webRoot, 'css', 'glass.css');
  const botModeCssPath = path.join(webRoot, 'css', 'botMode.css');
  const uiKitJsPath = path.join(webRoot, 'js', 'uiKit.js');
  const indexHtmlPath = path.join(webRoot, 'index.html');

  // 1. Spec & single-source CSS/JS contract
  if (!fs.existsSync(specPath)) {
    errors.push('Missing design-language/references/frontend/action-pill-group-spec.md');
  }
  if (!fs.existsSync(uiKitCssPath)) {
    errors.push('Missing src/main/resources/web/css/ui-kit.css');
  } else {
    const css = fs.readFileSync(uiKitCssPath, 'utf8');
    if (!/\.ui-pill-group(?:\s*,\s*\.[a-z0-9-]+)*\s*\{[\s\S]*?overflow:\s*visible\s*;/.test(css)) {
      errors.push('css/ui-kit.css: .ui-pill-group must declare overflow: visible so corner badges are not clipped');
    }
    if (!/\.ui-pill-group--compact\s*\{/.test(css)) {
      errors.push('css/ui-kit.css: missing .ui-pill-group--compact rule for dense panel/card headers');
    }
    if (!/\.ui-pill-btn[\s\S]*?border:\s*0\s*;/.test(css)) {
      errors.push('css/ui-kit.css: .ui-pill-btn must declare border: 0');
    }
    if (!/\.ui-pill-btn[\s\S]*?position:\s*relative\s*;[\s\S]*?overflow:\s*visible\s*;/.test(css)) {
      errors.push('css/ui-kit.css: .ui-pill-btn must declare position: relative and overflow: visible');
    }
  }

  if (!fs.existsSync(glassCssPath)) {
    errors.push('Missing src/main/resources/web/css/glass.css');
  } else {
    const glass = fs.readFileSync(glassCssPath, 'utf8');
    for (const cls of ['.ui-pill-group', '.action-pill-group', '.bot-topbar-pill', '.header-actions-pill', '.stand-fab-group.is-pill']) {
      if (!glass.includes(cls)) {
        errors.push(`css/glass.css: missing single-source glass registration for ${cls}`);
      }
    }
  }

  if (fs.existsSync(botModeCssPath)) {
    const botCss = fs.readFileSync(botModeCssPath, 'utf8');
    if (!/\.bot-topbar-pill\s*\{[\s\S]*?overflow:\s*visible\s*;/.test(botCss)) {
      errors.push('css/botMode.css: .bot-topbar-pill must declare overflow: visible');
    }
  }

  if (!fs.existsSync(uiKitJsPath)) {
    errors.push('Missing src/main/resources/web/js/uiKit.js');
  } else {
    const uiKitJs = fs.readFileSync(uiKitJsPath, 'utf8');
    if (!/export\s+function\s+createUiPillGroup\s*\(/.test(uiKitJs)) {
      errors.push('js/uiKit.js: missing export function createUiPillGroup');
    }
  }

  // 2. index.html enforced surfaces & generic container scan
  let checkedFiles = 0;
  if (!fs.existsSync(indexHtmlPath)) {
    errors.push('Missing src/main/resources/web/index.html');
  } else {
    checkedFiles += 1;
    const html = fs.readFileSync(indexHtmlPath, 'utf8');
    if (!/<div[^>]*id="bot-topbar-pill"[^>]*class="[^"]*\bbot-topbar-pill\b/.test(html)) {
      errors.push('index.html: #bot-topbar-pill must carry .bot-topbar-pill');
    }
    if (!/<div[^>]*id="header-actions-pill"[^>]*class="[^"]*\bheader-actions-pill\b/.test(html)) {
      errors.push('index.html: #header-actions-pill must carry .header-actions-pill');
    }
    const explorerBlock = html.match(/<div[^>]*class="([^"]*\bexplorer-actions\b[^"]*)"[^>]*>([\s\S]*?)<\/div>/);
    if (!explorerBlock) {
      errors.push('index.html: missing .explorer-actions container');
    } else {
      if (!/\bui-pill-group\b/.test(explorerBlock[1])) {
        errors.push('index.html: .explorer-actions must carry .ui-pill-group');
      }
      const btnClasses = [...explorerBlock[2].matchAll(/<button[^>]*class="([^"]*)"/g)].map((m) => m[1]);
      if (btnClasses.length < 2 || btnClasses.some((c) => !/\bui-pill-btn\b/.test(c))) {
        errors.push('index.html: all buttons inside .explorer-actions must carry .ui-pill-btn');
      }
    }

    // Generic multi-icon action container scan in index.html
    for (const m of html.matchAll(/<div[^>]*class="([^"]*\b(?:header-actions|card-actions|topbar-actions|panel-actions)\b[^"]*)"[^>]*>([\s\S]*?)<\/div>/g)) {
      const cls = m[1];
      const body = m[2];
      if (isExemptContainer(cls)) continue;
      const btnCount = (body.match(/<button\b/g) || []).length;
      if (btnCount >= 2 && !hasRegisteredPillClass(cls)) {
        errors.push(`index.html: multi-button action container "${cls}" (${btnCount} buttons) must use a registered pill-group class`);
      }
    }
  }

  // 3. JS enforced surfaces & generic container scan
  const jsFiles = walkJsFiles(path.join(webRoot, 'js'));
  for (const fullPath of jsFiles) {
    checkedFiles += 1;
    const rel = path.relative(rootDir, fullPath).replace(/\\/g, '/');
    const src = fs.readFileSync(fullPath, 'utf8');

    if (rel === 'src/main/resources/web/js/projectTab.js') {
      const hasContainer = /class="[^"]*\bproject-card-actions\b[^"]*\bui-pill-group\b/.test(src);
      const hasGitvizPill = /class="[^"]*\bproject-gitviz-btn\b[^"]*\bui-pill-btn\b/.test(src);
      const hasUnmountPill = /class="[^"]*\bproject-unmount-btn\b[^"]*\bui-pill-btn\b/.test(src);
      if (!hasContainer || !hasGitvizPill || !hasUnmountPill) {
        errors.push(`${rel}: project card header buttons (.project-gitviz-btn + .project-unmount-btn) must be wrapped in .project-card-actions.ui-pill-group with .ui-pill-btn`);
      }
    }

    if (rel === 'src/main/resources/web/js/canvas.js') {
      const hasContainer = /class="[^"]*\bdeck-card-actions\b[^"]*\bui-pill-group\b/.test(src);
      const hasXPill = /class="[^"]*\bdeck-card-x\b[^"]*\bui-pill-btn\b/.test(src);
      const hasPopPill = /className\s*=\s*['"][^'"]*\bdeck-card-pop\b[^'"]*\bui-pill-btn\b/.test(src);
      if (!hasContainer || !hasXPill || !hasPopPill) {
        errors.push(`${rel}: deck card corner buttons (.deck-card-pop + .deck-card-x) must be wrapped in .deck-card-actions.ui-pill-group with .ui-pill-btn`);
      }
    }

    if (rel === 'src/main/resources/web/js/todoTilesPanel.js') {
      const actionBlocks = [...src.matchAll(/<div[^>]*class="([^"]*\btd-header-actions\b[^"]*)"[^>]*>([\s\S]*?)<\/div>/g)];
      const badBlock = actionBlocks.some((m) => !/\bui-pill-group\b/.test(m[1]) || [...m[2].matchAll(/<button[^>]*class="([^"]*)"/g)].some((b) => !/\bui-pill-btn\b/.test(b[1])));
      if (!actionBlocks.length || badBlock) {
        errors.push(`${rel}: .td-header-actions must carry .ui-pill-group and all buttons inside must carry .ui-pill-btn`);
      }
    }

    if (rel === 'src/main/resources/web/js/mobile/chatChrome.js') {
      if (!/bot-topbar-pill/.test(src)) {
        errors.push(`${rel}: mobile topbar pill must use .bot-topbar-pill`);
      }
    }

    if (rel === 'src/main/resources/web/js/bgAgentPopup.js') {
      const hasHeaderPill = /className\s*:\s*['"][^'"]*\bbgagent-header-actions\b[^'"]*\b(?:ui-pill-group|action-pill-group)\b/.test(src);
      if (!hasHeaderPill) {
        errors.push(`${rel}: .bgagent-header-actions must use .ui-pill-group / .action-pill-group`);
      }
    }

    // Generic template scan for multi-button header/panel/card action containers
    for (const m of src.matchAll(/<div[^>]*class="([^"]*\b(?:header-actions|card-actions|topbar-actions|panel-actions)\b[^"]*)"[^>]*>([\s\S]*?)<\/div>/g)) {
      const cls = m[1];
      const body = m[2];
      if (isExemptContainer(cls)) continue;
      const btnCount = (body.match(/<button\b/g) || []).length;
      if (btnCount >= 2 && !hasRegisteredPillClass(cls)) {
        errors.push(`${rel}: multi-button action container "${cls}" (${btnCount} buttons) must use a registered pill-group class`);
      }
    }
  }

  return { ok: errors.length === 0, errors, checkedFiles };
}

if (process.argv[1] && path.resolve(process.argv[1]) === __filename) {
  const rootArg = process.argv.find((a) => a.startsWith('--root='));
  const rootDir = rootArg ? path.resolve(rootArg.slice('--root='.length)) : DEFAULT_ROOT;
  const res = runActionPillGroupAudit(rootDir);
  if (!res.ok) {
    console.error(`[check-action-pill-group] FAIL (${res.errors.length} issue(s)):`);
    for (const err of res.errors) console.error(`  - ${err}`);
    process.exit(1);
  }
  console.log(`[check-action-pill-group] OK (${res.checkedFiles} files checked, 0 violations)`);
}
