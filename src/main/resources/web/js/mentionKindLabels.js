// mentionKindLabels.js — `@`/`#` 补全弹层、胶囊与提及徽标里「候选类别」文案的**单一来源**。
//
// 作者令 2026-12-12（逐字）：「然后@的时候 kind现在好像还是代码的。」
//
// ── 根因（机械定位，不是口味问题）──
// 改前四处 provider 各自写 `t('mention.kindBot') || 'Bot'`。i18n.js:25-38 的 t() 在
// 字典缺键时**原样把键名返回**（`return key`，真值）⇒ `|| 'Bot'` 兜底**永不触发**，
// 屏幕上于是直接印出 `mention.kindBot` 这种代码标识。这不是假想：本仓另一条产品线
// （dev/main 的 locales/zh-CN.js）`mention.kind*` 四键并不存在，那里的 `@` 弹层每行
// 徽标就显示键名 —— 正是作者截图里「kind 还是代码的」的来源。
//
// ── 本模块的一件（与判据一一对应）──
//   `mentionKindLabel(kind)`：四类提及候选（Bot/好友/群聊/设备）与两种内联徽标
//   （只读）的**唯一**取词点。取词顺序 = ① 现行 locale 键（copy 仍归 locales/*.js 管，
//   不搬字面量）→ ② 内置中/英文兜底 → ③ 类别键本身（只为未知新类别留，绝不空串）。
//   **缺键永不回显键名**：这是本批把 `|| 'Bot'` 死兜底删掉的直接理由。
//
// 契约：
//   · 只读 `getLocale()`，不碰 DOM、不缓存 —— 切语言后下一次渲染即取新词。
//   · 未知 kind 一律回落 `bot` 文案（与 handoffCards.js:85 既有口径一致）。

import { t, getLocale } from './i18n.js';

/** kind → 现行 locale 的词条键（真源仍是 locales/*.js）。 */
const KIND_KEYS = {
  bot: 'mention.kindBot',
  friend: 'mention.kindFriend',
  group: 'mention.kindGroup',
  device: 'mention.kindDevice',
  readonly: 'mention.readOnly',
};

/** 内置兜底（按语言）：词条缺失时用它，**绝不**把键名交给用户。 */
const FALLBACK = {
  'zh-CN': {
    bot: '智能体',
    friend: '好友',
    group: '群聊',
    device: '设备',
    readonly: '只读',
  },
  en: {
    bot: 'Bot',
    friend: 'Friend',
    group: 'Group',
    device: 'Device',
    readonly: 'Read-only',
  },
};

const FALLBACK_ZH = FALLBACK['zh-CN'];

/**
 * 归一 kind：未知值一律落到 `bot`。
 * @param {string} kind
 * @returns {string}
 */
function normalizeKind(kind) {
  const k = String(kind == null ? '' : kind).trim().toLowerCase();
  return Object.prototype.hasOwnProperty.call(FALLBACK_ZH, k) ? k : 'bot';
}

/**
 * 提及候选类别的用户可读文案（单一来源）。
 * @param {string} kind `bot` | `friend` | `group` | `device` | `readonly`
 * @returns {string} 非空文案；缺词条时回落内置标签，**永不**返回 `mention.*` 键名
 */
export function mentionKindLabel(kind) {
  const k = normalizeKind(kind);
  const key = KIND_KEYS[k];
  if (key) {
    const localized = t(key);
    // i18n.js t() 缺键时原样返回键名 —— 那是代码标识，不是给用户的文案。
    if (localized && localized !== key) return localized;
  }
  const table = FALLBACK[getLocale()] || FALLBACK_ZH;
  return table[k] || FALLBACK_ZH[k];
}

/** 测试缝：本模块认得的 kind 全表（只读）。 */
export function mentionKindKinds() {
  return Object.keys(FALLBACK_ZH);
}
