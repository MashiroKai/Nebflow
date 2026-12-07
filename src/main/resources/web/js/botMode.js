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
  svg.setAttribute('viewBox', '0 0 11 11');
  svg.setAttribute('width', String(size));
  svg.setAttribute('height', String(size));
  svg.setAttribute('aria-hidden', 'true');
  svg.classList.add('bot-avatar-svg');

  const bg = document.createElementNS(svgNS, 'circle');
  bg.setAttribute('cx', '5.5');
  bg.setAttribute('cy', '5.5');
  bg.setAttribute('r', '5.5');
  bg.setAttribute('fill', color);
  bg.setAttribute('fill-opacity', '0.16');
  svg.appendChild(bg);

  for (let r = 0; r < 7; r++) {
    const row = String(pattern[r] || '');
    for (let c = 0; c < 7; c++) {
      if (row[c] === '1') {
        const px = document.createElementNS(svgNS, 'rect');
        px.setAttribute('x', String(c + 2));
        px.setAttribute('y', String(r + 2));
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

export function renderBotAvatarNode(botOrAvatar, size = 36) {
  const avatarUrl = botOrAvatar && typeof botOrAvatar.avatarUrl === 'string' ? botOrAvatar.avatarUrl.trim() : '';
  if (avatarUrl) {
    const img = document.createElement('img');
    img.className = 'bot-avatar-img';
    img.src = avatarUrl;
    img.alt = (botOrAvatar && botOrAvatar.name) ? String(botOrAvatar.name) : 'Bot';
    img.width = size;
    img.height = size;
    img.style.width = `${size}px`;
    img.style.height = `${size}px`;
    img.style.borderRadius = '50%';
    img.style.objectFit = 'cover';
    img.style.aspectRatio = '1 / 1';
    img.style.display = 'block';
    img.style.flexShrink = '0';
    img.draggable = false;
    return img;
  }
  const avatarObj = botOrAvatar && botOrAvatar.avatar ? botOrAvatar.avatar : botOrAvatar;
  return renderBotAvatarSvg(avatarObj, size);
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

export async function createBot({ name, avatar, intro, plugins = [], projectIds = [], modelRef = null }) {
  const res = await fetch('/api/bots', {
    method: 'POST',
    credentials: 'same-origin',
    headers: apiHeaders(true),
    body: JSON.stringify({ name, avatar, intro, plugins, projectIds, modelRef: modelRef || null }),
  });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(data.error || `HTTP ${res.status}`);
  return data.bot;
}

export async function updateBot(id, opts = {}) {
  const { name, avatar, intro, plugins, projectIds, modelRef } = opts;
  /** @type {Record<string, any>} */
  const payload = {};
  if (name !== undefined) payload.name = name;
  if (avatar !== undefined) payload.avatar = avatar;
  if (intro !== undefined) payload.intro = intro;
  if (plugins !== undefined) payload.plugins = plugins;
  if (projectIds !== undefined) payload.projectIds = projectIds;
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

export async function fetchAvailableProjects() {
  try {
    const res = await fetch('/api/projects', {
      method: 'GET',
      credentials: 'same-origin',
      headers: apiHeaders(false),
    });
    if (!res.ok) return [];
    const data = await res.json();
    return Array.isArray(data.projects) ? data.projects : [];
  } catch {
    return [];
  }
}

export async function fetchBotProfile(id) {
  const res = await fetch(`/api/bots/${encodeURIComponent(id)}/profile`, {
    method: 'GET',
    credentials: 'same-origin',
    headers: apiHeaders(false),
  });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(data.error || `HTTP ${res.status}`);
  return data;
}

export async function saveBotProfile(id, { name, soul }) {
  const res = await fetch(`/api/bots/${encodeURIComponent(id)}/profile`, {
    method: 'PUT',
    credentials: 'same-origin',
    headers: apiHeaders(true),
    body: JSON.stringify({ name, soul }),
  });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(data.error || `HTTP ${res.status}`);
  return data;
}

export async function uploadBotAvatar(id, dataUrl) {
  const res = await fetch(`/api/bots/${encodeURIComponent(id)}/avatar`, {
    method: 'PUT',
    credentials: 'same-origin',
    headers: apiHeaders(true),
    body: JSON.stringify({ dataUrl }),
  });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(data.error || `HTTP ${res.status}`);
  return data;
}

export async function deleteBotAvatar(id) {
  const res = await fetch(`/api/bots/${encodeURIComponent(id)}/avatar`, {
    method: 'DELETE',
    credentials: 'same-origin',
    headers: apiHeaders(false),
  });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(data.error || `HTTP ${res.status}`);
  return data;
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
    const res = await fetch('/api/plugins?type=bot', {
      method: 'GET',
      credentials: 'same-origin',
      headers: apiHeaders(false),
    });
    if (!res.ok) return [];
    const data = await res.json();
    const list = Array.isArray(data.plugins) ? data.plugins : [];
    return list.filter((p) => p && p.type === 'bot');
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

export function syncUpdatedBotCache(updated) {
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

  const avatarPreviewEl = document.createElement('div');
  avatarPreviewEl.className = 'bot-avatar-preview';
  avatarPreviewEl.setAttribute('aria-hidden', 'true');

  const cellButtons = [];
  function currentGridPattern() {
    return grid.map((row) => row.map((on) => (on ? '1' : '0')).join(''));
  }

  function paintGrid() {
    for (let r = 0; r < 7; r++) {
      for (let c = 0; c < 7; c++) {
        const btn = cellButtons[r * 7 + c];
        btn.style.background = grid[r][c] ? color : '';
        btn.setAttribute('aria-pressed', grid[r][c] ? 'true' : 'false');
      }
    }
    const previewBot = (isEdit && bot && typeof bot.avatarUrl === 'string' && bot.avatarUrl.trim())
      ? { name: bot.name || 'Bot', avatarUrl: bot.avatarUrl, avatar: { color, pattern: currentGridPattern() } }
      : { color, pattern: currentGridPattern() };
    avatarPreviewEl.replaceChildren(renderBotAvatarNode(previewBot, 48));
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
  editor.append(avatarPreviewEl, pixelGridEl, controls);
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

  // Projects M:N binding field
  const projectsField = document.createElement('div');
  projectsField.className = 'bot-field';
  const projectsLabel = document.createElement('span');
  projectsLabel.className = 'bot-field-label';
  projectsLabel.textContent = '归属项目（支持多选，仅勾选项目会注入该 Bot 上下文）';
  const projectsList = document.createElement('div');
  projectsList.className = 'bot-plugin-picker bot-project-picker';
  projectsList.textContent = '加载项目列表中…';
  projectsField.append(projectsLabel, projectsList);
  modal.appendChild(projectsField);

  const initialProjects = isEdit && Array.isArray(bot.projectIds) ? bot.projectIds : [];
  const selectedProjects = new Set(initialProjects);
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
  void fetchAvailableProjects().then((projects) => {
    projectsList.replaceChildren();
    const listToRender = [];
    const seen = new Set();
    for (const p of projects) {
      const pname = p && (p.name || p.id);
      if (!pname || seen.has(pname)) continue;
      seen.add(pname);
      listToRender.push({ name: pname, workspace: p.workspace || '' });
    }
    for (const name of selectedProjects) {
      if (!seen.has(name)) {
        seen.add(name);
        listToRender.push({ name, workspace: '已绑定项目' });
      }
    }
    if (!listToRender.length) {
      const empty = document.createElement('div');
      empty.className = 'bot-plugin-empty';
      empty.textContent = '暂无已挂载项目（可在项目面板添加后再绑定）';
      projectsList.appendChild(empty);
      return;
    }
    for (const p of listToRender) {
      const item = document.createElement('label');
      item.className = 'bot-plugin-item';
      const cb = document.createElement('input');
      cb.type = 'checkbox';
      cb.value = p.name;
      cb.checked = selectedProjects.has(p.name);
      cb.addEventListener('change', () => {
        if (cb.checked) selectedProjects.add(p.name);
        else selectedProjects.delete(p.name);
      });
      const textWrap = document.createElement('span');
      textWrap.className = 'bot-plugin-item-text';
      const pname = document.createElement('strong');
      pname.textContent = p.name;
      textWrap.appendChild(pname);
      if (p.workspace) {
        const pdesc = document.createElement('span');
        pdesc.className = 'bot-plugin-item-desc';
        pdesc.textContent = p.workspace;
        textWrap.appendChild(pdesc);
      }
      item.append(cb, textWrap);
      projectsList.appendChild(item);
    }
  });

  // Bot-type plugins selector (strictly GET /api/plugins?type=bot)
  const pluginsField = document.createElement('div');
  pluginsField.className = 'bot-field';
  const pluginsLabel = document.createElement('span');
  pluginsLabel.className = 'bot-field-label';
  pluginsLabel.textContent = 'Bot 型插件（仅展示可用于 Bot 的专有插件）';
  const pluginsList = document.createElement('div');
  pluginsList.className = 'bot-plugin-picker bot-type-plugin-picker';
  pluginsList.textContent = '加载 Bot 型插件列表中…';
  pluginsField.append(pluginsLabel, pluginsList);
  modal.appendChild(pluginsField);

  const initialPlugins = isEdit && Array.isArray(bot.plugins) ? bot.plugins : [];
  const selectedPlugins = new Set(initialPlugins);
  void fetchAvailablePlugins().then((plugins) => {
    pluginsList.replaceChildren();
    const listToRender = [];
    const seen = new Set();
    for (const p of plugins) {
      const pname = p && p.name;
      if (!pname || p.type !== 'bot' || seen.has(pname)) continue;
      seen.add(pname);
      listToRender.push({
        name: pname,
        description: p.description || '',
      });
    }
    for (const pname of selectedPlugins) {
      if (!seen.has(pname)) {
        seen.add(pname);
        listToRender.push({ name: pname, description: '已绑定插件' });
      }
    }
    if (!listToRender.length) {
      const empty = document.createElement('div');
      empty.className = 'bot-plugin-empty';
      empty.textContent = '暂无可用 Bot 型插件';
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
            projectIds: Array.from(selectedProjects),
            plugins: Array.from(selectedPlugins),
            modelRef: modelSelect.value.trim() || null,
          })
        : await createBot({
            name,
            avatar: { color, pattern },
            intro: introInput.value.trim(),
            projectIds: Array.from(selectedProjects),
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
  if (focusSection === 'projects') {
    projectsField.scrollIntoView({ block: 'center' });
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

/** Crop an image File to 256x256 square dataUrl (matching agentProfile.js). */
export async function cropSquareAvatarDataUrl(file) {
  const dataUrl = await new Promise((resolve, reject) => {
    const fr = new FileReader();
    fr.onload = () => resolve(String(fr.result || ''));
    fr.onerror = () => reject(new Error('读取图片失败'));
    fr.readAsDataURL(file);
  });
  const img = await new Promise((resolve, reject) => {
    const el = new Image();
    el.onload = () => resolve(el);
    el.onerror = () => reject(new Error('无法解析图片'));
    el.src = dataUrl;
  });
  const size = 256;
  const canvas = document.createElement('canvas');
  canvas.width = size;
  canvas.height = size;
  const ctx = canvas.getContext('2d');
  if (!ctx) throw new Error('Canvas unavailable');
  const side = Math.min(img.naturalWidth || img.width, img.naturalHeight || img.height);
  const sx = Math.max(0, Math.floor(((img.naturalWidth || img.width) - side) / 2));
  const sy = Math.max(0, Math.floor(((img.naturalHeight || img.height) - side) / 2));
  ctx.drawImage(img, sx, sy, side, side, 0, 0, size, size);
  return canvas.toDataURL('image/jpeg', 0.88);
}

/** Unified Bot Profile Sheet: Avatar (crop/upload) + Name + per-bot Soul.md only (no User/Memory). */
export function openBotProfileModal(bot) {
  if (!bot) return;
  document.querySelector('.bot-modal-backdrop')?.remove();
  let currentBot = { ...bot };

  const backdrop = document.createElement('div');
  backdrop.className = 'bot-modal-backdrop';
  backdrop.setAttribute('role', 'dialog');
  backdrop.setAttribute('aria-modal', 'true');
  backdrop.setAttribute('aria-label', `${currentBot.name || 'Bot'} 资料`);

  const modal = document.createElement('div');
  modal.className = 'bot-modal bot-profile-modal';

  const header = document.createElement('div');
  header.className = 'bot-profile-header';

  const avatarBtn = document.createElement('button');
  avatarBtn.type = 'button';
  avatarBtn.className = 'bot-profile-avatar-btn';
  avatarBtn.title = '点击更换头像';
  avatarBtn.setAttribute('aria-label', '点击更换头像');
  const renderAvatar = () => {
    avatarBtn.replaceChildren(renderBotAvatarNode(currentBot, 56));
  };
  renderAvatar();

  const fileInput = document.createElement('input');
  fileInput.type = 'file';
  fileInput.accept = 'image/*';
  fileInput.hidden = true;
  avatarBtn.addEventListener('click', () => fileInput.click());

  const titleWrap = document.createElement('div');
  titleWrap.className = 'bot-profile-title-wrap';
  const nameInput = document.createElement('input');
  nameInput.type = 'text';
  nameInput.className = 'bot-input bot-profile-name-input';
  nameInput.value = currentBot.name || '';
  nameInput.placeholder = 'Bot 名称';
  nameInput.setAttribute('aria-label', 'Bot 名称');
  const addrEl = document.createElement('div');
  addrEl.className = 'bot-profile-addr';
  addrEl.textContent = `bot:${currentBot.id}${currentBot.isDefault ? ' · 默认' : ''}`;
  const avatarActions = document.createElement('div');
  avatarActions.className = 'bot-profile-avatar-actions';
  const uploadHint = document.createElement('button');
  uploadHint.type = 'button';
  uploadHint.className = 'bot-profile-inline-btn';
  uploadHint.textContent = '更换头像';
  uploadHint.addEventListener('click', () => fileInput.click());
  const resetAvatarBtn = document.createElement('button');
  resetAvatarBtn.type = 'button';
  resetAvatarBtn.className = 'bot-profile-inline-btn';
  resetAvatarBtn.textContent = '恢复默认';
  resetAvatarBtn.hidden = !currentBot.avatarUrl;
  avatarActions.append(uploadHint, resetAvatarBtn);
  titleWrap.append(nameInput, addrEl, avatarActions);
  header.append(avatarBtn, fileInput, titleWrap);
  modal.appendChild(header);

  const soulSec = document.createElement('div');
  soulSec.className = 'bot-profile-section';
  const soulHead = document.createElement('div');
  soulHead.className = 'bot-profile-section-head';
  const soulLbl = document.createElement('label');
  soulLbl.className = 'bot-field-label';
  soulLbl.textContent = 'Soul.md（该 Bot 独立人格设定）';
  soulHead.appendChild(soulLbl);
  const soulInput = document.createElement('textarea');
  soulInput.className = 'bot-input bot-textarea bot-profile-soul-input';
  soulInput.rows = 8;
  soulInput.placeholder = '加载中…';
  soulInput.disabled = true;
  soulSec.append(soulHead, soulInput);
  modal.appendChild(soulSec);

  const errEl = document.createElement('div');
  errEl.className = 'bot-modal-error';
  modal.appendChild(errEl);

  fileInput.addEventListener('change', async () => {
    const file = fileInput.files?.[0];
    fileInput.value = '';
    if (!file) return;
    errEl.textContent = '';
    try {
      const cropped = await cropSquareAvatarDataUrl(file);
      const res = await uploadBotAvatar(currentBot.id, cropped);
      if (res && res.bot) {
        currentBot = res.bot;
        syncUpdatedBotCache(currentBot);
      } else if (res && res.avatarUrl) {
        currentBot = { ...currentBot, avatarUrl: res.avatarUrl };
        syncUpdatedBotCache(currentBot);
      }
      renderAvatar();
      resetAvatarBtn.hidden = !currentBot.avatarUrl;
    } catch (e) {
      errEl.textContent = e?.message || '头像上传失败';
    }
  });

  resetAvatarBtn.addEventListener('click', async () => {
    errEl.textContent = '';
    try {
      const res = await deleteBotAvatar(currentBot.id);
      if (res && res.bot) currentBot = res.bot;
      else currentBot = { ...currentBot, avatarUrl: null };
      syncUpdatedBotCache(currentBot);
      renderAvatar();
      resetAvatarBtn.hidden = true;
    } catch (e) {
      errEl.textContent = e?.message || '恢复默认头像失败';
    }
  });

  void fetchBotProfile(currentBot.id)
    .then((data) => {
      if (data && data.bot) {
        currentBot = data.bot;
        nameInput.value = currentBot.name || '';
        renderAvatar();
        resetAvatarBtn.hidden = !currentBot.avatarUrl;
      }
      soulInput.value = typeof data?.soul === 'string' ? data.soul : '';
      soulInput.placeholder = '描述该 Bot 的身份、语气与行为边界（仅属于该 Bot）';
      soulInput.disabled = false;
    })
    .catch((e) => {
      soulInput.placeholder = '加载 Soul 失败';
      soulInput.disabled = false;
      errEl.textContent = e?.message || '加载资料失败';
    });

  const close = () => {
    backdrop.remove();
    document.removeEventListener('keydown', onKey);
  };

  const actions = document.createElement('div');
  actions.className = 'bot-modal-actions';
  const closeBtn = document.createElement('button');
  closeBtn.type = 'button';
  closeBtn.className = 'bot-btn-secondary';
  closeBtn.textContent = '关闭';
  const editProjectsBtn = document.createElement('button');
  editProjectsBtn.type = 'button';
  editProjectsBtn.className = 'bot-btn-secondary';
  editProjectsBtn.textContent = '项目与模型';
  const saveBtn = document.createElement('button');
  saveBtn.type = 'button';
  saveBtn.className = 'bot-btn-primary';
  saveBtn.textContent = '保存';

  const onKey = (e) => {
    if (e.key === 'Escape') close();
  };
  document.addEventListener('keydown', onKey);
  closeBtn.addEventListener('click', close);
  backdrop.addEventListener('click', (e) => {
    if (e.target === backdrop) close();
  });
  editProjectsBtn.addEventListener('click', () => {
    close();
    openEditBotModal(currentBot, { focusSection: 'projects' });
  });
  saveBtn.addEventListener('click', async () => {
    const nextName = nameInput.value.trim();
    if (!nextName) {
      errEl.textContent = '请输入 Bot 名称';
      nameInput.focus();
      return;
    }
    errEl.textContent = '';
    saveBtn.disabled = true;
    try {
      const res = await saveBotProfile(currentBot.id, {
        name: nextName,
        soul: soulInput.value,
      });
      if (res && res.bot) {
        currentBot = res.bot;
        syncUpdatedBotCache(currentBot);
      }
      close();
    } catch (e) {
      errEl.textContent = e?.message || '保存失败，请重试';
      saveBtn.disabled = false;
    }
  });

  actions.append(closeBtn, editProjectsBtn, saveBtn);
  modal.appendChild(actions);
  backdrop.appendChild(modal);
  document.body.appendChild(backdrop);
}

let cachedBots = [];
let savedMainSessionId = null;

export function setCachedBots(bots) {
  cachedBots = Array.isArray(bots) ? bots : [];
  syncMainSessionChrome();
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

function countActiveBgAgentsForSession(sid) {
  const agents = (sid && state.sessionBgAgents && state.sessionBgAgents[sid]) || null;
  if (!agents) return 0;
  let n = 0;
  for (const aid of Object.keys(agents)) {
    const a = agents[aid];
    if (!a || a.done || a.ended) continue;
    const st = String(a.status || '').toLowerCase();
    if (st === 'processing' || st === 'running' || a.active === true) n += 1;
  }
  return n;
}

export function syncBotPillBadges(sid = state.activeSessionId) {
  const count = countActiveBgAgentsForSession(sid);
  document.querySelectorAll('.bot-topbar-pill [data-bot-action="bg-agents"] .bot-pill-badge').forEach((badge) => {
    badge.textContent = count > 99 ? '99+' : String(count);
    badge.hidden = count <= 0;
  });
}

let botTopbarPillBound = false;

function closeBotMoreMenu() {
  const menu = document.getElementById('bot-topbar-more-menu');
  if (menu) {
    menu.hidden = true;
    menu.classList.remove('open');
  }
  document.querySelectorAll('.bot-topbar-pill [data-bot-action="more"]').forEach((btn) => {
    btn.setAttribute('aria-expanded', 'false');
  });
}

export function toggleBotMoreMenu(anchorEl) {
  const menu = document.getElementById('bot-topbar-more-menu');
  if (!menu) return;
  const opening = menu.hidden || !menu.classList.contains('open');
  if (!opening) {
    closeBotMoreMenu();
    return;
  }
  if (anchorEl && typeof anchorEl.getBoundingClientRect === 'function') {
    const rect = anchorEl.getBoundingClientRect();
    menu.style.top = `${Math.round(rect.bottom + 8)}px`;
    menu.style.right = `${Math.max(12, Math.round(window.innerWidth - rect.right))}px`;
    menu.style.left = 'auto';
  }
  const canvasBtn = menu.querySelector('[data-bot-more="canvas"]');
  if (canvasBtn) canvasBtn.hidden = document.body.classList.contains('mobile-layer');
  menu.hidden = false;
  menu.classList.add('open');
  if (anchorEl) anchorEl.setAttribute('aria-expanded', 'true');
}

function initBotTopbarPill() {
  if (botTopbarPillBound) return;
  botTopbarPillBound = true;
  const pill = document.getElementById('bot-topbar-pill');
  if (pill) {
    pill.addEventListener('click', (e) => {
      const btn = e.target instanceof Element ? e.target.closest('[data-bot-action]') : null;
      if (!btn) return;
      e.stopPropagation();
      const action = btn.getAttribute('data-bot-action');
      if (action === 'search') {
        closeBotMoreMenu();
        document.getElementById('search-btn')?.click();
      } else if (action === 'auto-tasks') {
        closeBotMoreMenu();
        document.getElementById('reminder-btn')?.click();
      } else if (action === 'bg-agents') {
        closeBotMoreMenu();
        document.getElementById('bgagent-indicator')?.click();
      } else if (action === 'more') {
        toggleBotMoreMenu(btn);
      }
    });
  }
  const menu = document.getElementById('bot-topbar-more-menu');
  if (menu) {
    menu.addEventListener('click', (e) => {
      const btn = e.target instanceof Element ? e.target.closest('[data-bot-more]') : null;
      if (!btn) return;
      e.stopPropagation();
      const act = btn.getAttribute('data-bot-more');
      closeBotMoreMenu();
      if (act === 'profile') {
        const bot = getBotBySessionId(state.activeSessionId);
        if (bot) openBotProfileModal(bot);
      } else if (act === 'memory') {
        document.getElementById('memory-btn')?.click();
      } else if (act === 'canvas') {
        document.getElementById('canvas-toggle-btn')?.click();
      } else if (act === 'voice') {
        document.getElementById('voice-toggle-btn')?.click();
      } else if (act === 'bypass') {
        document.getElementById('bypass-toggle')?.click();
      }
    });
  }
  document.addEventListener('pointerdown', (e) => {
    const t = e.target;
    if (t instanceof Element && t.closest('#bot-topbar-more-menu, .bot-topbar-pill [data-bot-action="more"]')) return;
    closeBotMoreMenu();
  });
  window.addEventListener('nf:bg-agents-updated', () => syncBotPillBadges());
}

let lastSyncedSessionId = null;

export function syncMainSessionChrome() {
  initBotTopbarPill();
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
  state.activeBotId = (isSpecial && kind === 'bot' && botMatch?.id) ? botMatch.id : null;

  const pillEl = document.getElementById('bot-topbar-pill');
  if (pillEl) {
    pillEl.hidden = !(isSpecial && kind === 'bot');
  }
  closeBotMoreMenu();
  syncBotPillBadges(state.activeSessionId);

  uiBridge.setMobileChromeTaskHidden?.(kind === 'temp');

  const avatarEl = document.getElementById('bot-header-avatar');
  const agentAvatarBtn = document.getElementById('agent-avatar-btn');
  if (avatarEl) {
    avatarEl.replaceChildren();
    if (kind === 'bot') {
      avatarEl.appendChild(renderBotAvatarNode(botMatch, 24));
      avatarEl.hidden = false;
      avatarEl.title = 'Bot 资料与 Soul';
      avatarEl.onclick = () => { if (botMatch) openBotProfileModal(botMatch); };
      if (agentAvatarBtn) agentAvatarBtn.style.display = 'none';
    } else if (kind === 'temp') {
      avatarEl.appendChild(renderTempSessionIcon(20));
      avatarEl.hidden = false;
      avatarEl.title = '临时会话（不保留长期编排上下文）';
      avatarEl.onclick = null;
      if (agentAvatarBtn) agentAvatarBtn.style.display = 'none';
    } else {
      avatarEl.hidden = true;
      avatarEl.onclick = null;
      if (agentAvatarBtn) agentAvatarBtn.style.display = '';
    }
  }

  const sessionNameEl = document.getElementById('session-name');
  if (sessionNameEl && isSpecial) {
    sessionNameEl.textContent = (botMatch?.name || active?.name || '新对话');
    sessionNameEl.style.display = '';
  }

  const nextSid = state.activeSessionId || null;
  if (nextSid !== lastSyncedSessionId) {
    lastSyncedSessionId = nextSid;
    window.dispatchEvent(new CustomEvent('nf:session-switched', { detail: { sessionId: nextSid } }));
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

function createDashedBubbleSvg() {
  const svgNS = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(svgNS, 'svg');
  svg.setAttribute('viewBox', '0 0 24 24');
  svg.setAttribute('width', '22');
  svg.setAttribute('height', '22');
  svg.setAttribute('fill', 'none');
  svg.setAttribute('stroke', 'currentColor');
  svg.setAttribute('stroke-width', '2.1');
  svg.setAttribute('stroke-linecap', 'round');
  svg.setAttribute('stroke-linejoin', 'round');
  svg.setAttribute('aria-hidden', 'true');
  const arcs = [
    'M 6.2 7.2 A 7.5 7.5 0 0 1 17.8 7.2',
    'M 19.3 10.6 A 7.5 7.5 0 0 1 14.2 19.1',
    'M 10.4 19.3 L 4.5 20.5 L 5.7 15.2 A 7.5 7.5 0 0 1 4.7 10.6',
  ];
  for (const d of arcs) {
    const p = document.createElementNS(svgNS, 'path');
    p.setAttribute('d', d);
    svg.appendChild(p);
  }
  return svg;
}

function mountPanelFab({ panelId, fabKey, label, items = null, onClick = null, iconType = 'plus' }) {
  const panel = document.getElementById(panelId);
  if (!panel || panel.querySelector(`.bot-fab-wrap[data-bot-fab="${fabKey}"]`)) return;

  const wrap = document.createElement('div');
  wrap.className = 'bot-fab-wrap';
  wrap.dataset.botFab = fabKey;

  const btn = document.createElement('button');
  btn.type = 'button';
  btn.className = iconType === 'bubble'
    ? 'canvas-button ask-fab-base bot-fab-btn bot-fab-btn--bubble'
    : 'canvas-button ask-fab-base bot-fab-btn';
  btn.title = label;
  btn.setAttribute('aria-label', label);
  btn.appendChild(iconType === 'bubble' ? createDashedBubbleSvg() : createPlusSvg());

  if (Array.isArray(items) && items.length > 0) {
    const menu = document.createElement('div');
    menu.className = 'bot-fab-menu';
    menu.setAttribute('role', 'menu');
    menu.hidden = true;

    function setOpen(open) {
      menu.hidden = !open;
      btn.setAttribute('aria-expanded', open ? 'true' : 'false');
    }

    for (const entry of items) {
      const item = document.createElement('button');
      item.type = 'button';
      item.className = 'bot-fab-menu-item';
      item.setAttribute('role', 'menuitem');
      item.textContent = entry.label;
      item.addEventListener('click', (e) => {
        e.stopPropagation();
        setOpen(false);
        entry.onAction();
      });
      menu.appendChild(item);
    }

    btn.setAttribute('aria-expanded', 'false');
    btn.setAttribute('aria-haspopup', 'menu');
    btn.addEventListener('click', (e) => {
      e.stopPropagation();
      setOpen(menu.hidden);
    });

    document.addEventListener('click', (e) => {
      if (!menu.hidden && e.target instanceof Node && !wrap.contains(e.target)) setOpen(false);
    });
    document.addEventListener('keydown', (e) => {
      if (e.key === 'Escape' && !menu.hidden) setOpen(false);
    });

    wrap.append(menu, btn);
  } else {
    btn.addEventListener('click', (e) => {
      e.stopPropagation();
      if (typeof onClick === 'function') onClick();
    });
    wrap.appendChild(btn);
  }

  panel.appendChild(wrap);
}

export function initBotFabs() {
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

  if (!botEnabled() || state.parsedConfig == null) return;

  mountPanelFab({
    panelId: 'panel-contacts',
    fabKey: 'contacts',
    label: '添加 Bot 或朋友',
    iconType: 'plus',
    items: [
      { label: '添加 Bot', onAction: () => openCreateBotModal() },
      {
        label: '添加朋友',
        onAction: () => {
          const input = document.querySelector('#panel-contacts .fm-search-input');
          if (input instanceof HTMLInputElement) {
            input.scrollIntoView({ block: 'center', behavior: 'smooth' });
            input.focus();
          }
        },
      },
    ],
  });

  mountPanelFab({
    panelId: 'panel-messages',
    fabKey: 'messages',
    label: '发起临时会话',
    iconType: 'bubble',
    onClick: () => {
      void createTempSession().catch((err) => {
        console.warn('[botMode] createTempSession failed:', err);
      });
    },
  });
}
