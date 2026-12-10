#!/usr/bin/env node
// check-bot-identity-pill.mjs — 全站 Bot 头像+名字胶囊单点引用与实时联动静态门禁
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const DEFAULT_ROOT = path.resolve(__dirname, '..');

function parseRootArg(argv) {
  const arg = argv.find((a) => a.startsWith('--root='));
  return arg ? path.resolve(arg.slice('--root='.length)) : DEFAULT_ROOT;
}

function walkJsFiles(dir, out = []) {
  if (!fs.existsSync(dir)) return out;
  for (const ent of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, ent.name);
    if (ent.isDirectory()) {
      walkJsFiles(full, out);
    } else if (ent.isFile() && /\.(js|mjs)$/.test(ent.name)) {
      out.push(full);
    }
  }
  return out;
}

export function runBotIdentityPillAudit(rootDir = DEFAULT_ROOT) {
  const errors = [];
  const assert = (cond, msg) => {
    if (!cond) errors.push(msg);
  };
  const relPath = (p) => path.relative(rootDir, p).replace(/\\/g, '/');
  const read = (rel) => fs.readFileSync(path.join(rootDir, rel), 'utf8');
  const exists = (rel) => fs.existsSync(path.join(rootDir, rel));

  // 1. 单点组件与规范文件存在性检查
  const pillRel = 'src/main/resources/web/js/components/botIdentityPill.js';
  const cssRel = 'src/main/resources/web/css/botMode.css';
  const specRel = 'design-language/references/frontend/bot-identity-pill-spec.md';

  assert(exists(pillRel), `缺少统一单点组件 ${pillRel}`);
  assert(exists(cssRel), `缺少样式真源 ${cssRel}`);
  assert(exists(specRel), `缺少设计规范正文 ${specRel}`);

  if (exists(pillRel)) {
    const pillSrc = read(pillRel);
    for (const sym of [
      'resolveBotIdentity',
      'resolveBotDisplayName',
      'renderBotAvatar',
      'createBotIdentityPill',
      'botIdentityPillHtml',
      'hydrateBotIdentityPills',
      'syncAllBotIdentityPills',
      'subscribeBotIdentityUpdates',
    ]) {
      assert(pillSrc.includes(`export function ${sym}`), `${pillRel} 缺少导出 ${sym}`);
    }
    assert(
      pillSrc.includes('EVENTS.BOT_CACHE_UPDATED') && pillSrc.includes('EVENTS.BOT_LIST_CHANGED'),
      `${pillRel} 必须同时订阅 BOT_CACHE_UPDATED 与 BOT_LIST_CHANGED`,
    );
  }

  if (exists(cssRel)) {
    const cssSrc = read(cssRel);
    for (const cls of ['.bot-identity-pill', '.bot-identity-pill-av', '.bot-identity-pill-name']) {
      assert(cssSrc.includes(cls), `${cssRel} 缺少统一样式 ${cls}`);
    }
  }

  // 2. botMode.js 同步事件完备性
  const botModeRel = 'src/main/resources/web/js/botMode.js';
  if (exists(botModeRel)) {
    const bmSrc = read(botModeRel);
    const syncStart = bmSrc.indexOf('export function syncUpdatedBotCache');
    const syncEnd = syncStart >= 0 ? bmSrc.indexOf('\n}', syncStart) : -1;
    const syncSlice = syncStart >= 0 && syncEnd > syncStart ? bmSrc.slice(syncStart, syncEnd) : '';
    assert(
      syncSlice.includes('EVENTS.BOT_LIST_CHANGED') && syncSlice.includes('EVENTS.BOT_CACHE_UPDATED'),
      `${botModeRel} syncUpdatedBotCache 必须同时派发 BOT_LIST_CHANGED 与 BOT_CACHE_UPDATED`,
    );
  }

  // 3. 扫描前端 JS：禁止绕过单点组件私自拼装 Bot 胶囊/点状头像/私有像素渲染器
  const jsRoot = path.join(rootDir, 'src', 'main', 'resources', 'web', 'js');
  const files = walkJsFiles(jsRoot);

  for (const file of files) {
    const rel = relPath(file);
    const src = fs.readFileSync(file, 'utf8');

    // 禁止在业务模块残留旧式纯文字项目 Bot 徽标或手写 bg-task-bot 头像/圆点
    if (rel !== pillRel) {
      if (/\bproject-bot-badge\b/.test(src)) {
        errors.push(`${rel}: 禁止手写 .project-bot-badge，必须改用 botIdentityPill.js`);
      }
      if (/\bbg-task-bot-av\b|\bbg-task-bot-dot\b/.test(src)) {
        errors.push(`${rel}: 禁止手写 .bg-task-bot-av / .bg-task-bot-dot，必须改用 botIdentityPill.js`);
      }
    }

    // 禁止复制 renderLeafBotAvatar 等第二套像素头像渲染器
    if (rel !== pillRel && rel !== botModeRel && /\brenderLeafBotAvatar\b/.test(src)) {
      errors.push(`${rel}: 禁止私有 Bot 头像渲染器 renderLeafBotAvatar，必须复用 botIdentityPill.js`);
    }

    // 关键消费面必须接入 botIdentityPill.js
    if (rel === 'src/main/resources/web/js/projectTab.js') {
      assert(src.includes('botIdentityPill.js'), `${rel}: 必须接入 components/botIdentityPill.js`);
      assert(src.includes('botIdentityPillHtml(') && src.includes('hydrateBotIdentityPills('), `${rel}: 必须调用 botIdentityPillHtml + hydrateBotIdentityPills`);
    }
    if (rel === 'src/main/resources/web/js/main/bgAgents.js') {
      assert(src.includes('botIdentityPill.js'), `${rel}: 必须接入 components/botIdentityPill.js`);
      assert(src.includes('botIdentityPillHtml(') && src.includes('hydrateBotIdentityPills('), `${rel}: 必须调用 botIdentityPillHtml + hydrateBotIdentityPills`);
    }
    if (rel === 'src/main/resources/web/js/documentTermCard.js') {
      assert(src.includes('botIdentityPill.js') && src.includes('createBotIdentityPill('), `${rel}: 必须调用 createBotIdentityPill`);
    }
    if (rel === 'src/main/resources/web/js/mentionComplete.js') {
      assert(src.includes('botIdentityPill.js') && src.includes('resolveBotDisplayName('), `${rel}: 必须通过 resolveBotDisplayName 实时解析项目 Bot 名称`);
    }
    if (rel === 'src/main/resources/web/js/handoffCards.js') {
      assert(src.includes('botIdentityPill.js') && src.includes('createBotIdentityPill('), `${rel}: 必须调用 createBotIdentityPill`);
    }
  }

  return { ok: errors.length === 0, errors, checkedFiles: files.length };
}

const isMain = process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url);
if (isMain) {
  const rootDir = parseRootArg(process.argv.slice(2));
  const res = runBotIdentityPillAudit(rootDir);
  if (!res.ok) {
    console.error(`[check-bot-identity-pill] FAILED (${res.errors.length} errors):`);
    for (const e of res.errors) console.error('  - ' + e);
    process.exit(1);
  }
  console.log(`[check-bot-identity-pill] PASS (scanned ${res.checkedFiles} JS files, 0 violations)`);
}
