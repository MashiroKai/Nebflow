import { authHeaders } from './flowHelpers.js';
import state, { uiBridge } from './state.js';
import { sendWs, onMessage } from './ws.js';
import { resetChatForActiveSession } from './sidebar.js';
import { flipAvatarToAgent, restoreAvatarAccountFace } from './activityBar.js';
import { EVENTS, emit } from './events.js';
// 发布隐藏开关（bot-release-hide 批）：封存判据唯一真源，本文件只读不另立（见
// featureFlags.js:botEnabled）。封存时 **入口不挂**、渲染腿整支不动（零删除）。
import { botEnabled } from './featureFlags.js';

let botReturnBound = false;
let botFabConfigBound = false;

export const BOT_AVATAR_COLORS = [
  'var(--bot-palette-0)',
  'var(--bot-palette-1)',
  'var(--bot-palette-2)',
  'var(--bot-palette-3)',
  'var(--bot-palette-4)',
  'var(--bot-palette-5)',
];

export const BOT_AVATAR_PRESETS = [
  [
    '0111110',
    '1000001',
    '1010101',
    '1000001',
    '1011101',
    '1000001',
    '0111110',
  ],
  [
    '0011100',
    '0111110',
    '1101011',
    '1111111',
    '1101011',
    '0100010',
    '0011100',
  ],
  [
    '1000001',
    '0111110',
    '1101011',
    '1111111',
    '1110111',
    '0111110',
    '0100010',
  ],
  [
    '0110110',
    '1111111',
    '1101011',
    '1111111',
    '0111110',
    '0011100',
    '0001000',
  ],
];

function normalizePattern(pattern) {
  if (Array.isArray(pattern) && pattern.length === 7) return pattern;
  return BOT_AVATAR_PRESETS[0];
}

export function renderBotAvatarSvg(avatar, size = 36) {
  const color = (avatar && avatar.color) || BOT_AVATAR_COLORS[0];
  const pattern = normalizePattern(avatar && avatar.pattern);
  const svgNS = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(svgNS, 'svg');
  svg.setAttribute('viewBox', '0 0 9 9');
  svg.setAttribute('width', String(size));
  svg.setAttribute('height', String(size));
  svg.setAttribute('aria-hidden', 'true');
  svg.classList.add('bot-avatar-svg');

  const bg = document.createElementNS(svgNS, 'rect');
  bg.setAttribute('width', '9');
  bg.setAttribute('height', '9');
  bg.setAttribute('rx', '2');
  bg.setAttribute('fill', color);
  bg.setAttribute('fill-opacity', '0.16');
  svg.appendChild(bg);

  for (let r = 0; r < 7; r++) {
    const row = String(pattern[r] || '');
    for (let c = 0; c < 7; c++) {
      if (row[c] === '1') {
        const px = document.createElementNS(svgNS, 'rect');
        px.setAttribute('x', String(c + 1));
        px.setAttribute('y', String(r + 1));
        px.setAttribute('width', '1');
        px.setAttribute('height', '1');
        px.setAttribute('rx', '0.18');
        px.setAttribute('fill', color);
        svg.appendChild(px);
      }
    }
  }
  return svg;
}

function apiHeaders(json = false) {
  const h = { ...authHeaders() };
  if (json) h['Content-Type'] = 'application/json';
  return h;
}

export async function fetchBots() {
  const res = await fetch('/api/bots', {
    method: 'GET',
    credentials: 'same-origin',
    headers: apiHeaders(false),
  });
  if (!res.ok) throw new Error(`HTTP ${res.status}`);
  const data = await res.json();
  return Array.isArray(data.bots) ? data.bots : [];
}

export async function createBot({ name, avatar, intro, plugins = [], modelRef = null }) {
  const res = await fetch('/api/bots', {
    method: 'POST',
    credentials: 'same-origin',
    headers: apiHeaders(true),
    body: JSON.stringify({ name, avatar, intro, plugins, modelRef: modelRef || null }),
  });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(data.error || `HTTP ${res.status}`);
  return data.bot;
}

export async function updateBot(id, opts = {}) {
  const { name, avatar, intro, plugins, modelRef } = opts;
  /** @type {Record<string, any>} */
  const payload = {};
  if (name !== undefined) payload.name = name;
  if (avatar !== undefined) payload.avatar = avatar;
  if (intro !== undefined) payload.intro = intro;
  if (plugins !== undefined) payload.plugins = plugins;
  if (modelRef !== undefined) payload.modelRef = modelRef || null;
  const res = await fetch(`/api/bots/${encodeURIComponent(id)}`, {
    method: 'PUT',
    credentials: 'same-origin',
    headers: apiHeaders(true),
    body: JSON.stringify(payload),
  });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(data.error || `HTTP ${res.status}`);
  return data.bot;
}

export async function fetchAvailableModels() {
  try {
    const res = await fetch('/api/models', {
      method: 'GET',
      credentials: 'same-origin',
      headers: apiHeaders(false),
    });
    if (!res.ok) return [];
    const data = await res.json();
    return Array.isArray(data.models) ? data.models : [];
  } catch {
    return [];
  }
}

export async function fetchAvailablePlugins() {
  try {
    const res = await fetch('/api/plugins', {
      method: 'GET',
      credentials: 'same-origin',
      headers: apiHeaders(false),
    });
    if (!res.ok) return [];
    const data = await res.json();
    return Array.isArray(data.plugins) ? data.plugins : [];
  } catch {
    return [];
  }
}

export async function deleteBot(id) {
  const res = await fetch(`/api/bots/${encodeURIComponent(id)}`, {
    method: 'DELETE',
    credentials: 'same-origin',
    headers: apiHeaders(false),
  });
  if (!res.ok) throw new Error(`HTTP ${res.status}`);
  return res.json();
}

function syncUpdatedBotCache(updated) {
  if (!updated || !updated.id) return;
  const idx = cachedBots.findIndex((b) => b && b.id === updated.id);
  if (idx >= 0) {
    cachedBots = cachedBots.map((b, i) => (i === idx ? updated : b));
  } else {
    cachedBots = [...cachedBots, updated];
  }
  emit(window, EVENTS.BOT_LIST_CHANGED, { bot: updated });
  syncMainSessionChrome();
}

/**
 * @param {{ mode?: 'create'|'edit', bot?: any, onSaved?: (bot?: any) => void, focusSection?: string|null }} [opts]
 */
function openBotFormModal(opts = {}) {
  const { mode = 'create', bot = null, onSaved = undefined, focusSection = null } = opts;
  const isEdit = mode === 'edit' && bot;
  document.querySelector('.bot-modal-backdrop')?.remove();

  let color = (isEdit && bot.avatar && bot.avatar.color) || BOT_AVATAR_COLORS[0];
  let presetIdx = 0;
  const initPattern = isEdit && bot.avatar ? normalizePattern(bot.avatar.pattern) : BOT_AVATAR_PRESETS[0];
  let grid = initPattern.map((r) => String(r).split('').map((ch) => ch === '1'));

  const modalTitleText = isEdit ? `编辑 Bot · ${bot.name || ''}` : '新建常驻 Bot';
  const backdrop = document.createElement('div');
  backdrop.className = 'bot-modal-backdrop';
  backdrop.setAttribute('role', 'dialog');
  backdrop.setAttribute('aria-modal', 'true');
  backdrop.setAttribute('aria-label', modalTitleText);

  const modal = document.createElement('div');
  modal.className = 'bot-modal' + (isEdit ? ' bot-edit-modal' : '');

  const title = document.createElement('h3');
  title.className = 'bot-modal-title';
  title.textContent = modalTitleText;
  modal.appendChild(title);

  // Name field
  const nameField = document.createElement('div');
  nameField.className = 'bot-field';
  const nameLabel = document.createElement('label');
  nameLabel.className = 'bot-field-label';
  nameLabel.textContent = 'Bot 名称';
  const nameInput = document.createElement('input');
  nameInput.className = 'bot-input';
  nameInput.type = 'text';
  nameInput.placeholder = '例如：邮件小助手';
  nameInput.maxLength = 40;
  if (isEdit && bot.name) nameInput.value = bot.name;
  nameField.append(nameLabel, nameInput);
  modal.appendChild(nameField);

  // 7x7 Pixel Avatar editor
  const avatarField = document.createElement('div');
  avatarField.className = 'bot-field';
  const avatarLabel = document.createElement('span');
  avatarLabel.className = 'bot-field-label';
  avatarLabel.textContent = '头像（7×7 像素）';
  const editor = document.createElement('div');
  editor.className = 'bot-avatar-editor';

  const pixelGridEl = document.createElement('div');
  pixelGridEl.className = 'bot-pixel-grid';

  const cellButtons = [];
  function paintGrid() {
    for (let r = 0; r < 7; r++) {
      for (let c = 0; c < 7; c++) {
        const btn = cellButtons[r * 7 + c];
        btn.style.background = grid[r][c] ? color : '';
        btn.setAttribute('aria-pressed', grid[r][c] ? 'true' : 'false');
      }
    }
  }

  for (let r = 0; r < 7; r++) {
    for (let c = 0; c < 7; c++) {
      const cell = document.createElement('button');
      cell.type = 'button';
      cell.className = 'bot-pixel-cell';
      cell.setAttribute('aria-label', `像素 ${r + 1},${c + 1}`);
      cell.addEventListener('click', () => {
        grid[r][c] = !grid[r][c];
        paintGrid();
      });
      cellButtons.push(cell);
      pixelGridEl.appendChild(cell);
    }
  }

  const controls = document.createElement('div');
  controls.className = 'bot-avatar-controls';
  const colorRow = document.createElement('div');
  colorRow.className = 'bot-color-row';
  const swatches = BOT_AVATAR_COLORS.map((hex) => {
    const sw = document.createElement('button');
    sw.type = 'button';
    sw.className = 'bot-color-swatch' + (hex === color ? ' active' : '');
    sw.style.background = hex;
    sw.setAttribute('aria-label', `颜色 ${hex}`);
    sw.addEventListener('click', () => {
      color = hex;
      swatches.forEach((s) => s.classList.toggle('active', s === sw));
      paintGrid();
    });
    colorRow.appendChild(sw);
    return sw;
  });

  const presetBtn = document.createElement('button');
  presetBtn.type = 'button';
  presetBtn.className = 'bot-preset-btn';
  presetBtn.textContent = '换一个图案';
  presetBtn.addEventListener('click', () => {
    presetIdx = (presetIdx + 1) % BOT_AVATAR_PRESETS.length;
    grid = BOT_AVATAR_PRESETS[presetIdx].map((row) => row.split('').map((ch) => ch === '1'));
    paintGrid();
  });

  controls.append(colorRow, presetBtn);
  editor.append(pixelGridEl, controls);
  avatarField.append(avatarLabel, editor);
  modal.appendChild(avatarField);
  paintGrid();

  // Intro field
  const introField = document.createElement('div');
  introField.className = 'bot-field';
  const introLabel = document.createElement('label');
  introLabel.className = 'bot-field-label';
  introLabel.textContent = '人设 / 介绍';
  const introInput = document.createElement('textarea');
  introInput.className = 'bot-input bot-textarea';
  introInput.rows = 3;
  introInput.placeholder = '例如：你是日程小助手，只回答日程相关问题…';
  introInput.maxLength = 300;
  if (isEdit && bot.intro) introInput.value = bot.intro;
  introField.append(introLabel, introInput);
  modal.appendChild(introField);

  // Model field
  const modelField = document.createElement('div');
  modelField.className = 'bot-field';
  const modelLabel = document.createElement('label');
  modelLabel.className = 'bot-field-label';
  modelLabel.textContent = '模型（可选）';
  const modelSelect = document.createElement('select');
  modelSelect.className = 'bot-input bot-select';
  const defaultOpt = document.createElement('option');
  defaultOpt.value = '';
  defaultOpt.textContent = '跟随全局默认';
  modelSelect.appendChild(defaultOpt);
  const initialModelRef = isEdit && bot.modelRef ? String(bot.modelRef).trim() : '';
  if (initialModelRef) {
    const preOpt = document.createElement('option');
    preOpt.value = initialModelRef;
    preOpt.textContent = initialModelRef;
    modelSelect.appendChild(preOpt);
    modelSelect.value = initialModelRef;
  }
  modelField.append(modelLabel, modelSelect);
  modal.appendChild(modelField);

  // Plugins authorization field
  const pluginsField = document.createElement('div');
  pluginsField.className = 'bot-field';
  const pluginsLabel = document.createElement('span');
  pluginsLabel.className = 'bot-field-label';
  pluginsLabel.textContent = '授权插件（默认零工具，仅开放勾选能力）';
  const pluginsList = document.createElement('div');
  pluginsList.className = 'bot-plugin-picker';
  pluginsList.textContent = '加载插件列表中…';
  pluginsField.append(pluginsLabel, pluginsList);
  modal.appendChild(pluginsField);

  const initialPlugins = isEdit && Array.isArray(bot.plugins) ? bot.plugins : [];
  const selectedPlugins = new Set(initialPlugins);
  void fetchAvailableModels().then((models) => {
    const seen = new Set();
    for (const m of models) {
      if (!m || !m.ref) continue;
      seen.add(m.ref);
      const existing = Array.from(modelSelect.options).find((o) => o.value === m.ref);
      const label = m.label ? `${m.label} (${m.ref})` : m.ref;
      if (existing) {
        existing.textContent = label;
      } else {
        const opt = document.createElement('option');
        opt.value = m.ref;
        opt.textContent = label;
        modelSelect.appendChild(opt);
      }
    }
    if (initialModelRef && seen.has(initialModelRef)) {
      modelSelect.value = initialModelRef;
    }
  });
  void fetchAvailablePlugins().then((plugins) => {
    pluginsList.replaceChildren();
    const listToRender = [];
    const seen = new Set();
    for (const p of plugins) {
      if (!p || !p.name || seen.has(p.name)) continue;
      seen.add(p.name);
      listToRender.push(p);
    }
    for (const name of selectedPlugins) {
      if (!seen.has(name)) {
        seen.add(name);
        listToRender.push({ name, description: '当前已授权（未在已安装列表返回，取消勾选可移除）' });
      }
    }
    if (!listToRender.length) {
      const empty = document.createElement('div');
      empty.className = 'bot-plugin-empty';
      empty.textContent = '暂无已安装插件（默认无任何工具）';
      pluginsList.appendChild(empty);
      return;
    }
    for (const p of listToRender) {
      const item = document.createElement('label');
      item.className = 'bot-plugin-item';
      const cb = document.createElement('input');
      cb.type = 'checkbox';
      cb.value = p.name;
      cb.checked = selectedPlugins.has(p.name);
      cb.addEventListener('change', () => {
        if (cb.checked) selectedPlugins.add(p.name);
        else selectedPlugins.delete(p.name);
      });
      const textWrap = document.createElement('span');
      textWrap.className = 'bot-plugin-item-text';
      const pname = document.createElement('strong');
      pname.textContent = p.name;
      textWrap.appendChild(pname);
      if (p.description) {
        const pdesc = document.createElement('span');
        pdesc.className = 'bot-plugin-item-desc';
        pdesc.textContent = p.description;
        textWrap.appendChild(pdesc);
      }
      item.append(cb, textWrap);
      pluginsList.appendChild(item);
    }
  });

  const errEl = document.createElement('div');
  errEl.className = 'bot-modal-error';
  modal.appendChild(errEl);

  const actions = document.createElement('div');
  actions.className = 'bot-modal-actions';
  const cancelBtn = document.createElement('button');
  cancelBtn.type = 'button';
  cancelBtn.className = 'bot-btn-secondary';
  cancelBtn.textContent = '取消';
  const submitBtn = document.createElement('button');
  submitBtn.type = 'button';
  submitBtn.className = 'bot-btn-primary';
  submitBtn.textContent = isEdit ? '保存修改' : '创建 Bot';

  const close = () => {
    backdrop.remove();
    document.removeEventListener('keydown', onKey);
  };
  const onKey = (e) => {
    if (e.key === 'Escape') close();
  };
  document.addEventListener('keydown', onKey);
  cancelBtn.addEventListener('click', close);
  backdrop.addEventListener('click', (e) => {
    if (e.target === backdrop) close();
  });

  submitBtn.addEventListener('click', async () => {
    const name = nameInput.value.trim();
    if (!name) {
      errEl.textContent = '请输入 Bot 名称';
      nameInput.focus();
      return;
    }
    errEl.textContent = '';
    submitBtn.disabled = true;
    try {
      const pattern = grid.map((row) => row.map((v) => (v ? '1' : '0')).join(''));
      const saved = isEdit
        ? await updateBot(bot.id, {
            name,
            avatar: { color, pattern },
            intro: introInput.value.trim(),
            plugins: Array.from(selectedPlugins),
            modelRef: modelSelect.value.trim() || null,
          })
        : await createBot({
            name,
            avatar: { color, pattern },
            intro: introInput.value.trim(),
            plugins: Array.from(selectedPlugins),
            modelRef: modelSelect.value.trim() || null,
          });
      close();
      if (isEdit) {
        syncUpdatedBotCache(saved);
        if (typeof onSaved === 'function') onSaved(saved);
        else openBotProfileModal(saved);
      } else {
        emit(window, EVENTS.BOT_LIST_CHANGED, { bot: saved });
        if (typeof onSaved === 'function') onSaved(saved);
      }
    } catch (e) {
      errEl.textContent = e?.message || (isEdit ? '保存失败，请重试' : '创建失败，请重试');
      submitBtn.disabled = false;
    }
  });

  actions.append(cancelBtn, submitBtn);
  modal.appendChild(actions);
  backdrop.appendChild(modal);
  document.body.appendChild(backdrop);
  if (focusSection === 'plugins') {
    pluginsField.scrollIntoView({ block: 'center' });
  } else {
    nameInput.focus();
  }
}

/**
 * 打开新建常驻 Bot 弹窗。
 * @param {{ onCreated?: (bot?: any) => void }} [opts]
 * @returns {void}
 */
export function openCreateBotModal(opts = {}) {
  openBotFormModal({ mode: 'create', onSaved: opts.onCreated });
}

/**
 * 打开编辑常驻 Bot 弹窗（名称、头像、人设/介绍、模型、已授权插件）。
 * @param {any} bot
 * @param {{ onUpdated?: (bot?: any) => void, focusSection?: string }} [opts]
 * @returns {void}
 */
export function openEditBotModal(bot, opts = {}) {
  if (!bot) return;
  openBotFormModal({ mode: 'edit', bot, onSaved: opts.onUpdated, focusSection: opts.focusSection || null });
}

/** Bot Profile Card modal (with inline plugin add/remove & edit entry). */
export function openBotProfileModal(bot) {
  if (!bot) return;
  document.querySelector('.bot-modal-backdrop')?.remove();

  const backdrop = document.createElement('div');
  backdrop.className = 'bot-modal-backdrop';
  backdrop.setAttribute('role', 'dialog');
  backdrop.setAttribute('aria-modal', 'true');
  backdrop.setAttribute('aria-label', `${bot.name || 'Bot'} 资料卡`);

  const modal = document.createElement('div');
  modal.className = 'bot-modal bot-profile-modal';

  const header = document.createElement('div');
  header.className = 'bot-profile-header';
  header.appendChild(renderBotAvatarSvg(bot.avatar, 52));
  const titleWrap = document.createElement('div');
  titleWrap.className = 'bot-profile-title-wrap';
  const nameEl = document.createElement('div');
  nameEl.className = 'bot-profile-name';
  nameEl.textContent = bot.name || 'Bot';
  const addrEl = document.createElement('div');
  addrEl.className = 'bot-profile-addr';
  addrEl.textContent = `bot:${bot.name || bot.id} · ${bot.id}`;
  titleWrap.append(nameEl, addrEl);
  header.appendChild(titleWrap);
  modal.appendChild(header);

  const addSection = (label, valueNode, actionNode = null) => {
    const sec = document.createElement('div');
    sec.className = 'bot-profile-section';
    const lblRow = document.createElement('div');
    lblRow.className = 'bot-profile-section-head';
    const lbl = document.createElement('div');
    lbl.className = 'bot-field-label';
    lbl.textContent = label;
    lblRow.appendChild(lbl);
    if (actionNode) lblRow.appendChild(actionNode);
    sec.append(lblRow, valueNode);
    modal.appendChild(sec);
  };

  const introVal = document.createElement('div');
  introVal.className = 'bot-profile-value';
  introVal.textContent = bot.intro || '暂无介绍';
  addSection('人设 / 介绍', introVal);

  const modelVal = document.createElement('div');
  modelVal.className = 'bot-profile-value';
  modelVal.textContent = bot.modelRef || '跟随全局默认';
  addSection('模型配置', modelVal);

  const errEl = document.createElement('div');
  errEl.className = 'bot-modal-error';

  const close = () => {
    backdrop.remove();
    document.removeEventListener('keydown', onKey);
  };

  const pluginsVal = document.createElement('div');
  pluginsVal.className = 'bot-profile-plugins';
  const plugins = Array.isArray(bot.plugins) ? bot.plugins : [];
  if (plugins.length === 0) {
    const empty = document.createElement('span');
    empty.className = 'bot-profile-muted';
    empty.textContent = '无（默认零工具）';
    pluginsVal.appendChild(empty);
  } else {
    for (const p of plugins) {
      const chip = document.createElement('span');
      chip.className = 'bot-profile-plugin-chip';
      const chipText = document.createElement('span');
      chipText.textContent = p;
      const removeBtn = document.createElement('button');
      removeBtn.type = 'button';
      removeBtn.className = 'bot-profile-plugin-remove';
      removeBtn.setAttribute('aria-label', `移除插件 ${p}`);
      removeBtn.textContent = '×';
      removeBtn.addEventListener('click', async () => {
        removeBtn.disabled = true;
        errEl.textContent = '';
        try {
          const nextPlugins = plugins.filter((name) => name !== p);
          const updated = await updateBot(bot.id, { plugins: nextPlugins });
          syncUpdatedBotCache(updated);
          close();
          openBotProfileModal(updated);
        } catch (e) {
          errEl.textContent = e?.message || '移除插件失败，请重试';
          removeBtn.disabled = false;
        }
      });
      chip.append(chipText, removeBtn);
      pluginsVal.appendChild(chip);
    }
  }
  const addPluginBtn = document.createElement('button');
  addPluginBtn.type = 'button';
  addPluginBtn.className = 'bot-profile-inline-btn';
  addPluginBtn.textContent = '+ 添加插件';
  addPluginBtn.addEventListener('click', () => {
    close();
    openEditBotModal(bot, { focusSection: 'plugins' });
  });
  addSection(`已授权插件 (${plugins.length})`, pluginsVal, addPluginBtn);
  modal.appendChild(errEl);

  const actions = document.createElement('div');
  actions.className = 'bot-modal-actions';
  const closeBtn = document.createElement('button');
  closeBtn.type = 'button';
  closeBtn.className = 'bot-btn-secondary';
  closeBtn.textContent = '关闭';
  const editBtn = document.createElement('button');
  editBtn.type = 'button';
  editBtn.className = 'bot-btn-secondary';
  editBtn.textContent = '编辑资料';
  const chatBtn = document.createElement('button');
  chatBtn.type = 'button';
  chatBtn.className = 'bot-btn-primary';
  chatBtn.textContent = '发消息';

  const onKey = (e) => {
    if (e.key === 'Escape') close();
  };
  document.addEventListener('keydown', onKey);
  closeBtn.addEventListener('click', close);
  backdrop.addEventListener('click', (e) => {
    if (e.target === backdrop) close();
  });
  editBtn.addEventListener('click', () => {
    close();
    openEditBotModal(bot);
  });
  chatBtn.addEventListener('click', () => {
    close();
    openBotSession(bot);
  });

  actions.append(closeBtn, editBtn, chatBtn);
  modal.appendChild(actions);
  backdrop.appendChild(modal);
  document.body.appendChild(backdrop);
}

let cachedBots = [];
let savedMainSessionId = null;

export function setCachedBots(bots) {
  cachedBots = Array.isArray(bots) ? bots : [];
}

export function getCachedBots() {
  return cachedBots;
}

export function getBotBySessionId(sessionId) {
  if (!sessionId) return null;
  return cachedBots.find((b) => (b.sessionId || `bot-sess-${b.id}`) === sessionId) || null;
}

function isMainSession(s) {
  return s && s.sessionKind !== 'bot' && s.sessionKind !== 'temp';
}

function rememberMainSessionIfApplicable() {
  const curId = state.activeSessionId;
  if (!curId || !Array.isArray(state.sessions)) return;
  const cur = state.sessions.find((s) => s.id === curId);
  if (isMainSession(cur)) {
    savedMainSessionId = curId;
  }
}

function renderTempSessionIcon(size = 22) {
  const svgNS = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(svgNS, 'svg');
  svg.setAttribute('viewBox', '0 0 24 24');
  svg.setAttribute('width', String(size));
  svg.setAttribute('height', String(size));
  svg.setAttribute('fill', 'none');
  svg.setAttribute('stroke', 'currentColor');
  svg.setAttribute('stroke-width', '2');
  svg.setAttribute('stroke-linecap', 'round');
  svg.setAttribute('stroke-linejoin', 'round');
  svg.setAttribute('aria-hidden', 'true');
  const p = document.createElementNS(svgNS, 'path');
  p.setAttribute('d', 'M21 15a2 2 0 0 1-2 2H7l-4 4V5a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2z');
  svg.appendChild(p);
  return svg;
}

export function syncMainSessionChrome() {
  const mainEl = document.getElementById('main');
  if (!mainEl) return;
  const active = Array.isArray(state.sessions)
    ? state.sessions.find((s) => s.id === state.activeSessionId)
    : null;
  const botMatch = getBotBySessionId(state.activeSessionId);
  const kind = active?.sessionKind || (botMatch ? 'bot' : '');
  // 缺席配置不显示 bot/temp 特殊会话壳；会话数据与侧栏条目仍留存。
  const isSpecial = botEnabled() && (kind === 'bot' || kind === 'temp');

  if (isSpecial) {
    mainEl.dataset.sessionKind = kind;
  } else {
    delete mainEl.dataset.sessionKind;
  }

  const returnBtn = document.getElementById('bot-return-main-btn');
  if (returnBtn) returnBtn.hidden = !isSpecial;

  const mobileReturnBtn = document.getElementById('bot-mobile-return-btn');
  if (mobileReturnBtn) mobileReturnBtn.hidden = !isSpecial;

  uiBridge.setMobileChromeTaskHidden?.(isSpecial);

  if (!document.body.classList.contains('mobile-layer')) {
    if (isSpecial) {
      flipAvatarToAgent(() => returnToMainSession());
    } else {
      restoreAvatarAccountFace();
    }
  }

  const avatarEl = document.getElementById('bot-header-avatar');
  const agentAvatarBtn = document.getElementById('agent-avatar-btn');
  if (avatarEl) {
    avatarEl.replaceChildren();
    if (kind === 'bot') {
      avatarEl.appendChild(renderBotAvatarSvg(botMatch?.avatar, 24));
      avatarEl.hidden = false;
      if (agentAvatarBtn) agentAvatarBtn.style.display = 'none';
    } else if (kind === 'temp') {
      avatarEl.appendChild(renderTempSessionIcon(20));
      avatarEl.hidden = false;
      if (agentAvatarBtn) agentAvatarBtn.style.display = 'none';
    } else {
      avatarEl.hidden = true;
      if (agentAvatarBtn) agentAvatarBtn.style.display = '';
    }
  }

  const sessionNameEl = document.getElementById('session-name');
  if (sessionNameEl && isSpecial) {
    sessionNameEl.textContent = (botMatch?.name || active?.name || '新对话');
    sessionNameEl.style.display = '';
  }
}

export function returnToMainSession() {
  const sessions = Array.isArray(state.sessions) ? state.sessions : [];
  const target =
    (savedMainSessionId && sessions.find((s) => s.id === savedMainSessionId && isMainSession(s))) ||
    sessions.find(isMainSession);
  if (!target) return;
  state.activeSessionId = target.id;
  resetChatForActiveSession();
  syncMainSessionChrome();
  queueMicrotask(() => syncMainSessionChrome());
  emit(window, EVENTS.NEBFLOW_ROOT_NAME_CHANGE);
}

export function openSessionInMainWindow(sessionMeta) {
  if (!sessionMeta || !sessionMeta.id) return;
  rememberMainSessionIfApplicable();
  if (!Array.isArray(state.sessions)) state.sessions = [];
  if (!state.sessions.some((s) => s.id === sessionMeta.id)) {
    state.sessions = [sessionMeta, ...state.sessions];
  }
  state.activeSessionId = sessionMeta.id;
  resetChatForActiveSession();
  syncMainSessionChrome();
  queueMicrotask(() => syncMainSessionChrome());
  if (document.body.classList.contains('mobile-layer')) {
    uiBridge.focusMobileChatDock?.();
  }
  const input = document.getElementById('input');
  if (input && typeof input.focus === 'function') input.focus();
}

export function openBotSession(bot) {
  if (!bot || !botEnabled()) return;
  if (!cachedBots.some((b) => b.id === bot.id)) {
    cachedBots = [bot, ...cachedBots];
  }
  const sid = bot.sessionId || `bot-sess-${bot.id}`;
  openSessionInMainWindow({
    id: sid,
    name: bot.name || 'Bot',
    sessionKind: 'bot',
    createdAt: bot.createdAt || Date.now(),
    updatedAt: bot.updatedAt || Date.now(),
    hasUnread: false,
  });
}

export async function createTempSession() {
  rememberMainSessionIfApplicable();
  const res = await fetch('/api/sessions', {
    method: 'POST',
    credentials: 'same-origin',
    headers: apiHeaders(true),
    body: JSON.stringify({ name: '新对话', sessionKind: 'temp' }),
  });
  if (!res.ok) throw new Error(`HTTP ${res.status}`);
  const meta = await res.json();
  if (meta && meta.id) {
    openSessionInMainWindow({ ...meta, sessionKind: meta.sessionKind || 'temp' });
    sendWs({ type: 'getSessions' });
    emit(window, EVENTS.BOT_TEMP_SESSION_CREATED, { session: meta });
  }
  return meta;
}

function createPlusSvg() {
  const svgNS = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(svgNS, 'svg');
  svg.setAttribute('viewBox', '0 0 24 24');
  svg.setAttribute('width', '20');
  svg.setAttribute('height', '20');
  svg.setAttribute('fill', 'none');
  svg.setAttribute('stroke', 'currentColor');
  svg.setAttribute('stroke-width', '2');
  svg.setAttribute('stroke-linecap', 'round');
  svg.setAttribute('stroke-linejoin', 'round');
  svg.setAttribute('aria-hidden', 'true');
  const l1 = document.createElementNS(svgNS, 'line');
  l1.setAttribute('x1', '12'); l1.setAttribute('y1', '5');
  l1.setAttribute('x2', '12'); l1.setAttribute('y2', '19');
  const l2 = document.createElementNS(svgNS, 'line');
  l2.setAttribute('x1', '5'); l2.setAttribute('y1', '12');
  l2.setAttribute('x2', '19'); l2.setAttribute('y2', '12');
  svg.append(l1, l2);
  return svg;
}

function mountPanelFab({ panelId, fabKey, label, actionLabel, onAction }) {
  const panel = document.getElementById(panelId);
  if (!panel || panel.querySelector(`.bot-fab-wrap[data-bot-fab="${fabKey}"]`)) return;

  const wrap = document.createElement('div');
  wrap.className = 'bot-fab-wrap';
  wrap.dataset.botFab = fabKey;

  const menu = document.createElement('div');
  menu.className = 'bot-fab-menu';
  menu.setAttribute('role', 'menu');
  menu.hidden = true;

  const item = document.createElement('button');
  item.type = 'button';
  item.className = 'bot-fab-menu-item';
  item.setAttribute('role', 'menuitem');
  item.textContent = actionLabel;
  menu.appendChild(item);

  const btn = document.createElement('button');
  btn.type = 'button';
  btn.className = 'canvas-button ask-fab-base bot-fab-btn';
  btn.title = label;
  btn.setAttribute('aria-label', label);
  btn.setAttribute('aria-expanded', 'false');
  btn.setAttribute('aria-haspopup', 'menu');
  btn.appendChild(createPlusSvg());

  function setOpen(open) {
    menu.hidden = !open;
    btn.setAttribute('aria-expanded', open ? 'true' : 'false');
  }

  btn.addEventListener('click', (e) => {
    e.stopPropagation();
    setOpen(menu.hidden);
  });

  item.addEventListener('click', (e) => {
    e.stopPropagation();
    setOpen(false);
    onAction();
  });

  document.addEventListener('click', (e) => {
    if (!menu.hidden && e.target instanceof Node && !wrap.contains(e.target)) setOpen(false);
  });

  document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape' && !menu.hidden) setOpen(false);
  });

  wrap.append(menu, btn);
  panel.appendChild(wrap);
}

export function initBotFabs() {
  // 发布隐藏（bot-release-hide 批，featureFlags.js:botEnabled）：返回钮永远接回事件，
  // 但封存时两处 `+` 悬浮钮与按钮绑定整支不挂。会话类型显示由 syncMainSessionChrome
  // 单点判定。封存 ≠ 删：组件与功能均在位，开关打开即原样挂回。
  if (!botFabConfigBound) {
    botFabConfigBound = true;
    onMessage('configData', () => {
      syncMainSessionChrome();
      if (botEnabled()) {
        initBotFabs();
        emit(window, EVENTS.BOT_FEATURE_ENABLED);
      } else {
        document.querySelectorAll('.bot-fab-wrap').forEach((el) => el.remove());
        emit(window, EVENTS.BOT_FEATURE_DISABLED);
      }
    });
  }
  const returnBtn = document.getElementById('bot-return-main-btn');
  if (returnBtn && !returnBtn.dataset.botBound) {
    returnBtn.dataset.botBound = '1';
    returnBtn.addEventListener('click', () => returnToMainSession());
  }
  if (!botReturnBound) {
    botReturnBound = true;
    window.addEventListener(EVENTS.BOT_RETURN_MAIN, () => returnToMainSession());
  }

  if (!botEnabled() || state.parsedConfig == null) return;

  mountPanelFab({
    panelId: 'panel-contacts',
    fabKey: 'contacts',
    label: '新建常驻 Bot',
    actionLabel: '+ 新建常驻 Bot',
    onAction: () => openCreateBotModal(),
  });

  mountPanelFab({
    panelId: 'panel-messages',
    fabKey: 'messages',
    label: '发起临时会话',
    actionLabel: '+ 发起临时会话',
    onAction: () => {
      void createTempSession().catch((err) => {
        console.warn('[botMode] createTempSession failed:', err);
      });
    },
  });
}
