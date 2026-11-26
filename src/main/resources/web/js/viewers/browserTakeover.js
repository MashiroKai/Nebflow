// Ephemeral takeover viewer: no frame, key, or ticket persistence.
import { onMessage, sendWsIfOpen } from '../ws.js';
import { EVENTS } from '../events.js';
import { bindImeGuard, isImeComposing } from '../imeGuard.js';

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
      const button = document.createElement('button');
      button.type = 'button';
      button.className = 'takeover-card';
      button.textContent = '打开浏览器接管';
      button.style.cssText = 'min-height:44px;min-width:44px';
      button.addEventListener('click', () => requestBrowserTakeover(matchId));
      const matchId = match[1];
      fragment.append(button);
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

export function mountBrowserTakeover(pane, ticket, correlationId) {
  const status = document.createElement('div');
  const image = document.createElement('img');
  const finish = document.createElement('button');
  finish.textContent = '完成';
  image.tabIndex = 0;
  image.style.cssText = 'display:block;max-width:100%;max-height:75vh;touch-action:none';
  const viewportBox = document.createElement('div');
  viewportBox.dataset.nfContentGesture = '';
  viewportBox.style.cssText = 'overflow:auto;max-width:100%;max-height:75vh';
  viewportBox.append(image);
  const controls = document.createElement('div');
  const keyboard = document.createElement('button');
  keyboard.className = 'takeover-keyboard';
  keyboard.textContent = '键盘';
  const zoomIn = document.createElement('button');
  zoomIn.className = 'takeover-zoom-in';
  zoomIn.textContent = '放大';
  const zoomOut = document.createElement('button');
  zoomOut.textContent = '缩小';
  const pan = document.createElement('button');
  pan.textContent = '平移画面';
  pan.setAttribute('aria-pressed', 'false');
  let panning = false;
  pan.onclick = () => { panning = !panning; pan.setAttribute('aria-pressed', String(panning)); };
  const textInput = document.createElement('textarea');
  textInput.placeholder = '输入文字；完成后收起键盘';
  textInput.setAttribute('aria-label', '浏览器文字输入');
  textInput.hidden = true;
  for (const button of [keyboard, zoomIn, zoomOut, pan, finish]) {
    button.type = 'button';
    button.style.cssText = 'min-width:44px;min-height:44px';
  }
  controls.append(keyboard, zoomIn, zoomOut, pan);
  pane.replaceChildren(status, controls, viewportBox, textInput, finish);
  let zoom = 1;
  const updateZoom = () => {
    image.style.maxWidth = zoom === 1 ? '100%' : 'none';
    image.style.maxHeight = zoom === 1 ? '75vh' : 'none';
    image.style.width = zoom === 1 ? '' : `${zoom * 100}%`;
    image.style.height = 'auto';
  };
  zoomIn.onclick = () => { zoom = Math.min(3, zoom + 0.5); updateZoom(); };
  zoomOut.onclick = () => { zoom = Math.max(1, zoom - 0.5); updateZoom(); };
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
  return () => { if (!closed) { closed = true; socket.close(); image.removeAttribute('src'); } };
}
