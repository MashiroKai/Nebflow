// Ephemeral takeover viewer: no frame, key, or ticket persistence.
const disposers = new WeakMap();
export default {
  name: 'browser-takeover', label: '浏览器人工接管', extensions: [], binary: false, priority: 0,
  render(pane, ctx) { disposers.set(pane, mountBrowserTakeover(pane, ctx.ticket, ctx.correlationId)); },
  dispose(pane) { disposers.get(pane)?.(); disposers.delete(pane); },
};
import { onMessage, sendWsIfOpen } from '../ws.js';
import { EVENTS } from '../events.js';
import { bindImeGuard, isImeComposing } from '../imeGuard.js';
import { createIconsIn } from '../utils.js';
import { buildFileCard } from '../popArtifacts.js';
import { t } from '../i18n.js';
import { addElementRefToggle, viewerControlIcon } from './shared.js';
import { enableViewerZoom } from './zoom.js';

// Replace only rendered text nodes; malformed markers and code examples remain literal.
export function renderTakeoverCards(root) {
  const walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT);
  const nodes = [];
  while (walker.nextNode()) nodes.push(walker.currentNode);
  for (const node of nodes) {
    if (node.parentElement?.closest('code, pre, button, a')) continue;
    const text = node.nodeValue;
    const pattern = /\{\{takeover:([A-Za-z0-9_-]{1,128})\}\}/g;
    let match, last = 0;
    const fragment = document.createDocumentFragment();
    while ((match = pattern.exec(text))) {
      fragment.append(document.createTextNode(text.slice(last, match.index)));
      const matchId = match[1];
      const open = () => requestBrowserTakeover(matchId);
      const card = buildFileCard({ name: '浏览器接管', ext: 'html' }, { subNote: '打开浏览器接管', onOpen: open });
      card.classList.add('takeover-card');
      const icon = card.querySelector('.fc-icon');
      icon.classList.remove('html');
      icon.classList.add('code');
      card.querySelector('.fc-sub').textContent = '浏览器 · 打开浏览器接管';
      icon.innerHTML = viewerControlIcon('globe');
      fragment.append(card);
      last = pattern.lastIndex;
    }
    if (last) { fragment.append(document.createTextNode(text.slice(last))); node.parentNode.replaceChild(fragment, node); }
  }
}

let awaiting = false;
export function requestBrowserTakeover(correlationId) {
  if (awaiting) return;
  awaiting = true;
  const unsubscribe = onMessage('browserTakeoverTicketResult', async message => {
    if (message.correlationId !== correlationId) return;
    unsubscribe();
    awaiting = false;
    if (message.error) { window.alert(message.error); return; }
    const { openWorkspaceItem } = await import('../canvas.js');
    await openWorkspaceItem({ id: `browser-takeover:${correlationId}`, itemType: 'browser-takeover', correlationId, ticket: message.ticket });
  });
  if (!sendWsIfOpen({ type: 'browserTakeoverTicket', correlationId })) {
    unsubscribe(); awaiting = false;
    window.alert('连接不可用，请重新尝试');
  }
}

// ── BU 按需围观入口批 · 支4（2026-12-02）：Pop 卡状态行订阅单点 ─────────────
// 卡面状态行（等待中/已超时）的唯一真相 = 引擎账本（askhostState 查询 →
// askhostStateResult 回执）。引擎不推送超时（core → gateway 反向分层边不造），
// 翻面时机由前端补：①订阅即查一次；②页面可见期每 60s 轻轮询一次（隐藏页零查询）。
// 一个连接只挂一个 onMessage，按 correlationId 分发到注册回调；无订阅者时停表。
const stateSubs = new Map(); // correlationId -> Set<callback(state)>
let stateListening = false;
let stateTimer = null;
function ensureStateListener() {
  if (stateListening) return;
  stateListening = true;
  onMessage('askhostStateResult', message => {
    const callbacks = stateSubs.get(message.correlationId);
    if (callbacks) for (const cb of [...callbacks]) cb(String(message.state || ''));
  });
  stateTimer = setInterval(() => {
    if (document.visibilityState !== 'visible' || !stateSubs.size) return;
    for (const [id, callbacks] of stateSubs) if (callbacks.size) sendWsIfOpen({ type: 'askhostState', correlationId: id });
  }, 60000);
}
/** 注册一个接管请求的状态观察者。返回退订函数（终态翻面后调用，停轮询）。
 *  连接级 onMessage 一经挂载终身保留（重复挂会叠加分派；空表分派 = no-op）。 */
export function watchTakeoverState(correlationId, callback) {
  ensureStateListener();
  let set = stateSubs.get(correlationId);
  if (!set) { set = new Set(); stateSubs.set(correlationId, set); }
  set.add(callback);
  sendWsIfOpen({ type: 'askhostState', correlationId });
  return () => {
    set.delete(callback);
    if (!set.size) {
      stateSubs.delete(correlationId);
      if (!stateSubs.size && stateTimer) { clearInterval(stateTimer); stateTimer = null; }
    }
  };
}

export function mountBrowserTakeover(pane, ticket, correlationId) {
  pane.classList.add('takeover-viewer');
  const status = document.createElement('span');
  status.className = 'takeover-status';
  const image = document.createElement('img');
  const finish = document.createElement('button');
  finish.innerHTML = viewerControlIcon('check');
  finish.setAttribute('aria-label', '完成');
  finish.title = '完成';
  image.tabIndex = 0;
  image.className = 'takeover-image';
  const viewportBox = document.createElement('div');
  viewportBox.dataset.nfContentGesture = '';
  viewportBox.className = 'takeover-viewport';
  const stage = document.createElement('div');
  stage.className = 'takeover-stage';
  const overlay = document.createElement('div');
  overlay.className = 'takeover-elements';
  stage.append(image, overlay);
  viewportBox.append(stage);
  let selecting = false;
  const select = addElementRefToggle(pane, { onToggle: active => {
    selecting = active;
    select.setAttribute('aria-label', t(active ? 'ref.exitSelect' : 'ref.selectElement'));
    overlay.replaceChildren();
    if (active) send({ type: 'elements' });
  } });
  select.classList.add('takeover-select');
  select.setAttribute('aria-label', t('ref.selectElement'));
  const keyboard = document.createElement('button');
  keyboard.className = 'takeover-keyboard';
  keyboard.textContent = '键盘';
  const zoomIn = document.createElement('button');
  zoomIn.className = 'canvas-button canvas-source-toggle takeover-zoom-in';
  zoomIn.setAttribute('aria-label', '放大');
  zoomIn.innerHTML = viewerControlIcon('plus');
  const zoomOut = document.createElement('button');
  zoomOut.className = 'canvas-button canvas-source-toggle takeover-zoom-out';
  zoomOut.setAttribute('aria-label', '缩小');
  zoomOut.innerHTML = viewerControlIcon('minus');
  const pan = document.createElement('button');
  pan.textContent = '平移画面';
  pan.setAttribute('aria-pressed', 'false');
  let panning = false;
  pan.onclick = () => { panning = !panning; pan.setAttribute('aria-pressed', String(panning)); };
  const textInput = document.createElement('textarea');
  textInput.placeholder = '输入文字；完成后收起键盘';
  textInput.setAttribute('aria-label', '浏览器文字输入');
  textInput.hidden = true;
  for (const button of [select, keyboard, zoomIn, zoomOut, pan, finish]) button.type = 'button';
  finish.className = 'canvas-button canvas-ref-select takeover-finish';
  const menu = document.createElement('div');
  menu.className = 'takeover-menu';
  menu.hidden = true;
  const more = document.createElement('button');
  more.type = 'button';
  more.className = 'canvas-button canvas-source-toggle takeover-more';
  more.innerHTML = viewerControlIcon('more');
  more.setAttribute('aria-label', '更多操作');
  more.onclick = () => { menu.hidden = !menu.hidden; more.setAttribute('aria-expanded', String(!menu.hidden)); };
  menu.append(status, pan, keyboard);
  pane.replaceChildren(viewportBox, textInput, zoomOut, zoomIn, select, more, finish, menu);
  select.style.display = '';
  createIconsIn(pane);
  let zoom = 1;
  const updateZoom = () => {
    image.style.maxWidth = zoom === 1 ? '100%' : 'none';
    image.style.maxHeight = zoom === 1 ? '75vh' : 'none';
    image.style.width = zoom === 1 ? '' : '100%';
    image.style.height = 'auto';
    stage.style.width = zoom === 1 ? '' : `${zoom * 100}%`;
    stage.style.maxWidth = zoom === 1 ? '' : 'none';
    if (selecting) send({ type: 'elements' });
  };
  const sharedZoom = enableViewerZoom(pane, { min: 1, max: 3, getScale: () => zoom, applyScale: value => { zoom = value; updateZoom(); }, reset: () => { zoom = 1; updateZoom(); }, attachTo: viewportBox, controls: 'mobile-gesture' });
  zoomIn.onclick = () => { zoom = Math.min(3, zoom + 0.5); updateZoom(); sharedZoom.setPct(zoom); };
  zoomOut.onclick = () => { zoom = Math.max(1, zoom - 0.5); updateZoom(); sharedZoom.setPct(zoom); };
  keyboard.onclick = () => {
    textInput.hidden = !textInput.hidden;
    keyboard.textContent = textInput.hidden ? '键盘' : '收起键盘';
    if (textInput.hidden) textInput.blur(); else textInput.focus();
  };
  const scheme = location.protocol === 'https:' ? 'wss:' : 'ws:';
  const socket = new WebSocket(`${scheme}//${location.host}/ws/browser-takeover`);
  let closed = false;
  let viewport = null;
  const send = data => { if (socket.readyState === WebSocket.OPEN) socket.send(JSON.stringify(data)); };
  socket.onopen = () => { send({ type: 'start', ticket }); ticket = null; };
  socket.onmessage = event => {
    const msg = JSON.parse(event.data);
    if (msg.type === 'frame') {
      viewport = msg.frame.metadata;
      image.src = `data:image/jpeg;base64,${msg.frame.data}`;
    }
    if (msg.type === 'elements' && selecting && viewport) {
      overlay.replaceChildren();
      const width = viewport.deviceWidth || image.naturalWidth, height = viewport.deviceHeight || image.naturalHeight;
      for (const item of msg.list || []) {
        if (![item.x, item.y, item.w, item.h].every(Number.isFinite) || item.w <= 0 || item.h <= 0) continue;
        const target = document.createElement('button');
        target.type = 'button'; target.className = 'takeover-element';
        target.setAttribute('aria-label', item.label || item.role || '元素');
        target.style.left = `${item.x / width * 100}%`; target.style.top = `${item.y / height * 100}%`;
        target.style.width = `${item.w / width * 100}%`; target.style.height = `${item.h / height * 100}%`;
        target.onpointerenter = () => target.setAttribute('data-nf-ref-hover', '');
        target.onpointerleave = () => target.removeAttribute('data-nf-ref-hover');
        target.onclick = () => {
          target.setAttribute('data-nf-ref-picked', '');
          const point = { x: item.x + item.w / 2, y: item.y + item.h / 2, button: 'left', clickCount: 1 };
          input({ type: 'mousePressed', ...point }); input({ type: 'mouseReleased', ...point });
          setTimeout(() => target.removeAttribute('data-nf-ref-picked'), 200);
        };
        overlay.append(target);
      }
    }
    if (msg.type === 'status') status.textContent = msg.error || (msg.timedOut ? '该请求已超时，agent 已恢复运行' : '正在接管');
    if (msg.type === 'finish') window.dispatchEvent(new CustomEvent(EVENTS.BROWSER_TAKEOVER_FINISHED, { detail: { correlationId } }));
  };
  socket.onerror = () => { status.textContent = '画面流启动失败；可在运行 stand 的机器前操作真实浏览器窗口'; };
  const coords = event => {
    const r = image.getBoundingClientRect();
    const width = viewport?.deviceWidth || image.naturalWidth;
    const height = viewport?.deviceHeight || image.naturalHeight;
    return { x: Math.max(0, (event.clientX - r.left) * width / r.width), y: Math.max(0, (event.clientY - r.top) * height / r.height) };
  };
  const input = event => send({ type: 'input', event });
  let touch = null;
  image.onpointerdown = event => {
    image.focus(); image.setPointerCapture(event.pointerId);
    if (event.pointerType === 'touch') touch = { x: event.clientX, y: event.clientY, moved: false };
    else input({ type: 'mousePressed', ...coords(event), button: 'left', clickCount: 1 });
  };
  image.onpointermove = event => {
    if (touch && event.pointerType === 'touch') {
      const dx = touch.x - event.clientX, dy = touch.y - event.clientY;
      if (Math.abs(dx) + Math.abs(dy) > 1) {
        touch.moved = true;
        if (panning) { viewportBox.scrollLeft += dx; viewportBox.scrollTop += dy; }
        else input({ type: 'mouseWheel', ...coords(event), deltaX: dx, deltaY: dy });
      }
      touch.x = event.clientX; touch.y = event.clientY;
    } else input({ type: 'mouseMoved', ...coords(event), button: event.buttons ? 'left' : 'none' });
  };
  image.onpointerup = event => {
    if (touch && event.pointerType === 'touch') {
      if (!touch.moved) { input({ type: 'mousePressed', ...coords(event), button: 'left', clickCount: 1 }); input({ type: 'mouseReleased', ...coords(event), button: 'left', clickCount: 1 }); }
      touch = null;
    } else input({ type: 'mouseReleased', ...coords(event), button: 'left', clickCount: 1 });
  };
  bindImeGuard(textInput);
  textInput.addEventListener('input', event => {
    if (isImeComposing(event, textInput) && /** @type {InputEvent} */ (event).inputType !== 'insertFromComposition') return;
    if (textInput.value) input({ type: 'insertText', text: textInput.value });
    textInput.value = '';
  });
  textInput.addEventListener('keydown', event => {
    if (isImeComposing(event, textInput)) return;
    if (['Enter', 'Backspace', 'ArrowLeft', 'ArrowRight', 'ArrowUp', 'ArrowDown'].includes(event.key)) {
      event.preventDefault();
      input({ type: 'keyDown', key: event.key, code: event.code });
    }
  });
  textInput.addEventListener('keyup', event => {
    if (['Enter', 'Backspace', 'ArrowLeft', 'ArrowRight', 'ArrowUp', 'ArrowDown'].includes(event.key))
      input({ type: 'keyUp', key: event.key, code: event.code });
  });
  image.onwheel = event => { event.preventDefault(); input({ type: 'mouseWheel', ...coords(event), deltaX: event.deltaX, deltaY: event.deltaY }); };
  image.onkeydown = event => { event.preventDefault(); if (event.key.length === 1 && !event.ctrlKey && !event.metaKey) input({ type: 'insertText', text: event.key }); else input({ type: 'keyDown', key: event.key, code: event.code }); };
  image.onkeyup = event => { if (event.key.length !== 1) input({ type: 'keyUp', key: event.key, code: event.code }); };
  finish.onclick = () => send({ type: 'finish' });
  return () => { if (!closed) { closed = true; sharedZoom.destroy(); socket.close(); image.removeAttribute('src'); pane.classList.remove('takeover-viewer'); } };
}
