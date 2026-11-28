// panelSearch.js — 桌面「消息」面板顶部搜索框（desktop-search-field 批 2026-11-17）
// 作者令：「然后电脑端的消息 顶部应该要有搜索的框 同时优化一下样式 联系人搜索
//  那边也是 风格和手机端的搜索框保持一致」。
//
// 形态（与手机常驻条同构，微信桌面口径）：
//   · 面板头（.panel-header）之下、会话列表（#fm-conversations）之上常驻一条
//     搜索框 —— 输入行 = socialSearchCore.buildFieldShell（两端同一构建器，
//     材质 .nf-glass / 几何 css/searchField.css 的 --sfs-* 令牌单源）；
//   · 检索引擎 = socialSearchCore.createSocialMessageSearch（与手机消息页
//     **同一实现**）：跨会话社交消息客户端检索 —— conversationSnapshot() 会话
//     快照（messages.js 列表同源；极早期回落 api.getConversations）→ 范围档
//     过滤（全部/好友/设备/群聊 chips）→ 逐会话 api.getMessages 前向分页扫描
//     （50/页 × 每段 20 页，段尾「加载更多（本会话）」续扫到最早一条）→
//     按会话分组 + <mark> 高亮 + 点行 openConversation + revealMessage 定位。
//     **零新后端**（/api/search/chat 是 agent 会话历史搜索，与此无关）。
//   · 输入即搜（300ms 去抖）/ Enter 即搜 / Esc 与清空键 = 清空回列表 /
//     空态 = 列表照常（条常驻）；无结果 = 状态行「未找到 · 提示」。
//   · 快捷键：Mod+Shift+K 聚焦搜索框，走 keymap.registerShortcut 单源注册
//     （键位所有权纪律见 keymap.js 头注；Mod+K = 命令面板、Mod+F = agent
//     会话搜索（chatSearch），均已名花有主）。
//
// 边界：只追加自有节点；封存态（features.friends OFF）main.js 不调 init ⇒ 不建。

import { t } from './i18n.js';
import { createIconsIn } from './utils.js';
import { registerShortcut } from './keymap.js';
import { createSocialMessageSearch, buildFieldShell } from './socialSearchCore.js';
import { isImeComposing } from './imeGuard.js';

/** @type {ReturnType<typeof createSocialMessageSearch>|null} */
let engine = null;

function buildMsgSearch() {
  const panel = document.querySelector('#panel-messages');
  if (!panel || panel.querySelector('.fm-msg-search')) return;
  const header = panel.querySelector('.panel-header');

  const wrap = document.createElement('div');
  wrap.className = 'fm-msg-search panel-top-search';
  wrap.setAttribute('role', 'search');
  wrap.setAttribute('aria-label', t('mhsearch.placeholder'));

  const input = document.createElement('input');
  input.type = 'text';
  input.autocomplete = 'off';
  input.id = 'fm-msg-search-input';
  const { shell, clear } = buildFieldShell(input, { placeholder: t('mhsearch.placeholder') });

  const status = document.createElement('div');
  status.className = 'mh-search-status';
  status.setAttribute('role', 'status');
  status.setAttribute('aria-live', 'polite');
  status.hidden = true;

  const results = document.createElement('div');
  results.className = 'mh-search-results';

  const note = document.createElement('div');
  note.className = 'mh-search-note';
  note.textContent = t('mhsearch.scanPartial');

  engine = createSocialMessageSearch({
    input,
    resultsHost: results,
    statusEl: status,
    boundedGateway: true,
    // 有查询 ⇒ 会话列表让位、结果流自滚（CSS 判据 = .has-query，与手机页同构）。
    onHasQuery: (has) => wrap.classList.toggle('has-query', has),
  });
  const scopeRow = engine.scopeRow();

  wrap.append(shell, scopeRow, status, results, note);
  panel.insertBefore(wrap, header ? header.nextSibling : panel.firstChild);
  if (typeof lucide !== 'undefined') createIconsIn(wrap);

  input.addEventListener('input', () => engine?.onValueInput());
  input.addEventListener('keydown', (e) => {
    // 🔴 IME 判定批（2026-11-26 22:0x，作者令「裸 Enter 没有 IME 判定——中文输入法
    // 回车会误触发」）：组字期的一切按键归输入法（isImeComposing 单点，
    // js/imeGuard.js:86-89；绝不读原始标志、不另写判定）。
    if (isImeComposing(e, input)) return;
    if (e.key === 'Escape') {
      // Esc = 清空回列表（与手机条同语义）。
      e.preventDefault();
      clear.click();
    } else if (e.key === 'Enter') {
      e.preventDefault();
      engine?.submitNow();
    }
  });
}

/** Mod+Shift+K：消息面板可见时聚焦搜索框。
 *  注册走 keymap 单源（combo 所有权纪律）；「面板激活」暂留在 handler 内判
 *  （keyContext 尚无侧栏面板上下文键 —— 迁移期形态，入表时挪进 when）。 */
function bindShortcut() {
  registerShortcut({
    id: 'panel.messages.searchFocus',
    combo: 'Mod+Shift+K',
    description: '消息面板：聚焦搜索框',
    group: '导航',
    handler: () => {
      const panel = document.querySelector('#panel-messages');
      if (!panel || !panel.classList.contains('active')) return;
      const input = /** @type {HTMLInputElement|null} */ (document.querySelector('#fm-msg-search-input'));
      if (!input) return;
      input.focus();
      input.select();
    },
  });
}

let wired = false;

/** 装配入口（main.js 好友门控内调用，与 initContacts/initMessages 同拍）。 */
export function initPanelSearch() {
  if (wired) return;
  wired = true;
  buildMsgSearch();
  bindShortcut();
  window.addEventListener('locale-changed', () => {
    const wrap = document.querySelector('#panel-messages .fm-msg-search');
    if (!wrap) return;
    const input = /** @type {HTMLInputElement|null} */ (wrap.querySelector('.sf-field-input'));
    if (input) {
      input.placeholder = t('mhsearch.placeholder');
      input.setAttribute('aria-label', t('mhsearch.placeholder'));
    }
    wrap.setAttribute('aria-label', t('mhsearch.placeholder'));
    wrap.querySelector('.sf-field-clear')?.setAttribute('aria-label', t('mhsearch.clear'));
    const note = wrap.querySelector('.mh-search-note');
    if (note) note.textContent = t('mhsearch.capNote');
  });
}
