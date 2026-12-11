// mediaOpenRoute.js — 媒体点击行为统一路由（P16 批 2026-11-11 作者令逐字：
// 「电脑端的媒体统一都是canvas打开，手机端的媒体统一都是直接打开，但是要注意好
// 交互和居中」）。
//
// 定位：媒体点击入口（Pop 媒体卡 / markdown 气泡图 / 帧消息图片 / 工具卡图片引用件
// / chatSearch 媒体结果 / 三窗媒体附件卡）的**分流单点**。改前各入口行为分裂——
// 有的开 Canvas（带 path 的 Pop 媒体、三窗附件卡）、有的开灯箱全屏放大（pathless
// Pop 媒体、markdown 图、帧消息）——同一类东西两种行为，即作者报的「行为会不统一」。
// 本模块之后：
//   · 手机层（body.mobile-layer）——**一切**媒体点击 = `openMediaDirect`：铸 URL
//     交给系统预览（新标签页原生显示，捏合缩放/关闭都归系统），应用内不再弹面板
//     也不再叠灯箱；
//   · Desktop media with a path uses the injected openPopArtifact /
//     workspace-open-item entry point. Pathless media keeps the lightbox:
//     Canvas requires a file path (issue 491). Inline bytes may be thumbnails;
//     once a saved path is available, the same item can use Canvas.
//
// URL 链（openMediaDirect 的取数纪律——禁第三条取字节路，全部是应用既有出口）：
//   ① resolver（uploads 路由，用户附件面）——社交通道/用户媒体的指针登记路；
//   ② ticketUrl（/api/nf-file 铸票）——工作区文件/原始本机路径；
//   ③ data:/blob: → fetch → objectURL——内联字节；http(s) 原样（远程由系统处理）。
//   全链尽空 ⇒ 返回 false，调用方落各自的灯箱兜底（本模块不知道灯箱，禁回指）。
//
// 模块纪律：叶子——只 import events/nfTicket/mobile/popSheet（三者都不回指本模块），
// Canvas 单点经参数注入（调用方传 openPopArtifact 或其懒加载包装），灯箱兜底经
// 参数注入。blob URL 生命周期：手机直开的新标签页活在 opener 存续期内，本模块
// 只保留「上一枚」待换新时回收（立即 revoke 会杀掉刚打开的系统预览页）。

import { ticketUrl } from './nfTicket.js';

/** 上一枚本模块发出的 objectURL（手机直开腿）；下次直开时回收上一枚。 */
let lastDirectObjectUrl = '';

function adoptObjectUrl(url) {
  if (lastDirectObjectUrl && lastDirectObjectUrl !== url) {
    try { URL.revokeObjectURL(lastDirectObjectUrl); } catch (e) { /* already dead */ }
  }
  lastDirectObjectUrl = url;
  return url;
}

/** 本模块发出的 objectURL 在页卸载时兜底回收（正常路径 = 下一枚换新时回收）。 */
if (typeof window !== 'undefined') {
  window.addEventListener('pagehide', () => {
    if (lastDirectObjectUrl) { try { URL.revokeObjectURL(lastDirectObjectUrl); } catch (e) { /* noop */ } }
    lastDirectObjectUrl = '';
  });
}

/**
 * 直开 URL 链：resolver > ticketUrl > 内联字节 objectURL > 远程原样。
 * @param {{path?: string, src?: string, blob?: Blob, resolver?: (path: string) => string}} item
 * @returns {Promise<string>} '' = 无可开 URL（调用方走灯箱兜底）
 */
export async function mediaDirectUrl(item) {
  if (!item) return '';
  if (typeof item.resolver === 'function' && item.path) {
    try {
      const u = item.resolver(item.path);
      if (u) return u;
    } catch (e) { /* resolver 拒答 ⇒ 落下一腿（mediaface-resolver-fallback 同语义） */ }
  }
  if (item.path) {
    try { return await ticketUrl(item.path); } catch (e) { /* 铸票败 ⇒ 落下一腿 */ }
  }
  // 发送侧本机句柄 / 好友面整件字节（调用方取好的 Blob）——objectURL 进本模块
  // 生命周期登记（上一枚换新时回收）。
  if (item.blob && typeof item.blob.size === 'number' && item.blob.size > 0) {
    try { return adoptObjectUrl(URL.createObjectURL(item.blob)); } catch (e) { /* 落下一腿 */ }
  }
  const s = item.src;
  if (typeof s === 'string' && s) {
    if (s.startsWith('data:') || s.startsWith('blob:')) {
      try { return adoptObjectUrl(URL.createObjectURL(await (await fetch(s)).blob())); } catch (e) { /* 落下一腿 */ }
    } else if (/^https?:/i.test(s)) {
      return s;
    } else if (s.startsWith('/uploads/') || s.startsWith('/api/')) {
      // 同源 Web 路由（用户附件 uploads 面 / API 面）——浏览器可直接导航，
      // 不是本机路径（mobile-image-lightbox 批：画廊「在标签页打开」入口会把
      // 已水合的 /uploads 缩略 URL 递进来，落到下一条腿会被当 FS 路径铸票 404）。
      return s;
    } else if (s.startsWith('/')) {
      // 原始本机路径（工具卡图片引用件的 md src 形态）——同一铸票路。
      try { return await ticketUrl(s); } catch (e) { /* 落下一腿 */ }
    }
  }
  return '';
}

/**
 * 手机端直开（系统预览）。**预约式**（activityBar.js / neblink.js 同款先例）：
 * 先在用户手势调用栈内同步开一枚空白页占位（铸票是异步腿——await 之后才
 * window.open 会被弹窗拦截器吃掉），URL 到手后导航该页；全链尽空 ⇒ 关掉占位页
 * 返回 false（调用方落灯箱兜底）。导航目标永不为 data:（内联字节先转 objectURL，
 * 顶帧 data: 导航被现代浏览器禁止；blob:/同源 http(s) 均可导航）。
 * @param {{path?: string, src?: string, blob?: Blob, name?: string, resolver?: (path: string) => string}} item
 * @returns {Promise<boolean>}
 */
export async function openMediaDirect(item) {
  let tab = null;
  try { tab = window.open('about:blank', '_blank'); } catch (e) { /* popup blocked */ }
  if (!tab) return false;
  const url = await mediaDirectUrl(item);
  if (!url) {
    try { tab.close(); } catch (e) { /* 已被用户关掉 */ }
    return false;
  }
  try { tab.location.href = url; } catch (e) { /* 占位页已被用户关闭：放弃 */ }
  return true;
}

/**
 * 媒体点击路由单点。
 *
 * mobile-image-lightbox 批（2026-11-17 作者令「现在手机端点图片为什么会单独
 * 打开一个标签页 我想的是像微信那样的弹窗就行了」）：手机腿**图片**改开应用内
 * 画廊（lightbox.openImageGallery——遮罩居中大图/滑动切图/页码/下滑关闭/「在
 * 标签页打开」次级入口）；视频与其他附件照旧 openMediaDirect 系统直开。桌面
 * 分支一行不动。动态 import 是既有防环先例（lightbox.js 静态依赖本模块，
 * utils.js 同款反向动态引入）。
 *
 * @param {any} item
 *   调用方面上已有的媒体项形状（popArtifacts item / 帧消息 payload / 裸 {src,path}）。
 */
export function mediaKind(item) {
  if (!item) return '';
  const name = String(item.name || item.path || '').split(/[?#]/)[0].toLowerCase();
  // A document extension is authoritative even when an upstream MIME is wrong.
  if (/\.(pdf|html?|md|txt|js|ts|json|xml|csv|docx?|xlsx?|pptx?|zip)$/.test(name)) return '';
  const mime = String(item.mime || item.type || item.blob?.type || '').toLowerCase().split(';')[0];
  if (mime && mime !== 'application/octet-stream') {
    if (/^image\//.test(mime)) return 'image';
    if (/^video\//.test(mime)) return 'video';
    if (/^audio\//.test(mime)) return 'audio';
    return '';
  }
  if (/\.(png|jpe?g|gif|webp|bmp|svg|avif|heic)$/.test(name)) return 'image';
  if (/\.(mp4|webm|mov|ogv|m4v)$/.test(name)) return 'video';
  if (/\.(mp3|wav|ogg|m4a|aac|flac|opus)$/.test(name)) return 'audio';
  return ['image', 'video', 'audio'].includes(item.kind) ? item.kind : '';
}

function normalizeGalleryItem(it, el) {
  const out = { ...it, kind: mediaKind(it) };
  if (el instanceof HTMLImageElement && el.complete && el.naturalWidth > 0) {
    const s = el.currentSrc || el.src || '';
    if (s) out.previewSrc = s;
  } else if (el instanceof HTMLVideoElement) {
    const s = el.currentSrc || el.src || '';
    if (s) out.previewSrc = s;
    if (el.readyState >= 2) out.previewReady = true;
    if (el.poster) out.poster = el.poster;
  }
  return out;
}

function pickHydratedFaceEl(els, fallbackEl) {
  if (!Array.isArray(els) || !els.length) return fallbackEl;
  for (const el of els) {
    if (el instanceof HTMLImageElement && el.complete && el.naturalWidth > 0 && (el.currentSrc || el.src)) return el;
    if (el instanceof HTMLVideoElement && (el.currentSrc || el.src)) return el;
  }
  return els[0] || fallbackEl;
}

/**
 * Collect all image and video items in the current session's chat stream
 * (`#messages`) in chronological DOM order, across Pop stacks, flat Pop cards,
 * user media attachments, image refs, and markdown bubble images.
 * Skips Ask cards (`.option-box`) and quoted previews (`.msg-quote`, `.quote-block`).
 * Returns `null` when the clicked item does not belong to `#messages` (e.g.
 * Canvas docs, search drawer, friends windows), so callers keep their own scope.
 */
export function collectSessionMedia(anchorItem, anchorEl) {
  if (typeof document === 'undefined') return null;
  const msgs = document.getElementById('messages') || document.getElementById('chat');
  if (!msgs) return null;
  if (anchorEl && !msgs.contains(anchorEl)) return null;

  const entries = [];
  const nodes = msgs.querySelectorAll('.pop-stack-area, .pop-media-flat, img.nf-zoom-img');
  for (const el of nodes) {
    if (el.closest('.option-box, .msg-quote, .quote-block, [hidden]')) continue;
    if (el.classList.contains('pop-stack-area') || el.classList.contains('pop-media-flat')) {
      const faces = /** @type {any} */ (el).popFaces;
      if (!Array.isArray(faces)) continue;
      const row = el.closest('.row');
      const totalFaces = faces.length;
      faces.forEach((face, fi) => {
        if (!face || !face.item) return;
        const k = mediaKind(face.item);
        if (k !== 'image' && k !== 'video') return;
        const faceEl = pickHydratedFaceEl(face.els, el);
        const norm = normalizeGalleryItem(face.item, faceEl);
        if (row) {
          const itemPath = face.item.path || face.item.remotePath || '';
          const itemName = face.item.name || itemPath.split(/[\\/]/).pop() || '';
          const itemDesc = totalFaces > 1 ? {
            kind: 'image',
            fileName: itemName,
            path: itemPath,
            attachments: [{
              type: k,
              name: itemName,
              path: itemPath,
              preview: (typeof face.item.src === 'string' && face.item.src.startsWith('data:')) ? face.item.src : undefined,
            }],
            itemIndex: fi,
            itemTotal: totalFaces,
          } : null;
          norm.onQuote = () => import('./msgQuote.js').then(({ quoteRow }) => quoteRow(row, itemDesc));
        }
        entries.push({
          item: norm,
          raw: face.item,
          el: faceEl,
        });
      });
      continue;
    }
    if (el.matches('img.nf-zoom-img')) {
      if (el.closest('.pop-stack-area, .pop-media-flat')) continue;
      const img = /** @type {HTMLImageElement} */ (el);
      const src = img.currentSrc || img.src || '';
      const dsPath = (img.dataset && img.dataset.nfMdPath) || '';
      const path = dsPath || (src.startsWith('/') && !src.startsWith('//') && !src.startsWith('/uploads/') && !src.startsWith('/api/') ? src : '');
      const row = /** @type {any} */ (img.closest('.row'));
      const canQuoteRow = !!(row && (row.__nfQuoteDesc || (row.dataset && row.dataset.msgId)));
      const item = {
        kind: 'image',
        name: img.alt || (path ? path.split('/').pop() : '') || '',
        src,
        path,
        previewSrc: (img.complete && img.naturalWidth > 0 && src) ? src : '',
        ...(canQuoteRow ? { onQuote: () => import('./msgQuote.js').then(({ quoteRow }) => quoteRow(row)) } : {}),
      };
      entries.push({ item, raw: null, el: img });
    }
  }
  if (!entries.length) return null;

  let idx = entries.findIndex(e => e.raw && e.raw === anchorItem);
  if (idx < 0 && anchorEl) idx = entries.findIndex(e => e.el === anchorEl);
  if (idx < 0) return null;
  return { items: entries.map(e => e.item), index: idx };
}

export function routeMediaClick(item, openCanvas, fallback, group, index, anchorEl) {
  const kind = mediaKind(item);
  if (!kind) {
    if (item && item.path) {
      // 跨机 Pop 批（2026-11-29）：远端引用件把来源身份一并上交（openPopArtifact
      // 第 3/4 参缺省 = 本地件，行为与改前逐字节同值）。
      openCanvas(item.path, item.name || String(item.path).split('/').pop(), item.device, item.remotePath);
    } else fallback();
    return;
  }
  let list = (Array.isArray(group) && group.length ? group : [item]).filter(it => mediaKind(it)).map(it => normalizeGalleryItem(it, it === item ? anchorEl : null));
  let i = Math.max(0, (Array.isArray(group) && group.length ? group : [item]).filter(it => mediaKind(it)).indexOf(item));
  if (kind === 'image' || kind === 'video') {
    const session = collectSessionMedia(item, anchorEl);
    if (session && session.items.length) {
      list = session.items;
      i = session.index;
    }
  }
  import('./lightbox.js').then(lb => {
    if (!lb.openImageGallery(list, i)) fallback();
  }).catch(fallback);
}
