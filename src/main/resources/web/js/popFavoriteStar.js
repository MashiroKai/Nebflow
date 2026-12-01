// popFavoriteStar.js — Pop 交付行 footer 星标收藏（pop-favorite-star 批 2026-12-01）。
//
// 作者令（2026-12-01 20:01 逐字）：「然后给我们 pop 的文件 以及图片视频 都可以直接收藏
// 不需要点开 在 footer 加一个星星的收藏按钮就行」。
//
// 定位：装配在 Pop 交付行（buildPopArtifactRow）的组 footer 徽章内，与下载键同族
// （.msg-copy 基类 + .msg-fav 标记类）；一颗星管该行全部 Pop 条目，每个条目各成一条
// 收藏记录（写入口唯一 = canvasFavorites.toggleFavoritePath，去重/置顶在 core 层）。
// 星态：全部条目已收藏 = 点亮（is-on）；部分 = 不亮，点击补齐其余；点亮时点击 = 全部取消
// （沿用「点星标即可取消收藏」）。点亮动效复用 canvas 胶囊的 is-pop 回弹。
// 身份：存持久路径（本机件 = 原路径；跨机件 = pickup 持久副本路径），不存一次性 ticket。
//
// 模块纪律：叶子模块（只 import canvasFavorites / canvasFavoritesCore / i18n）——
// 被 popArtifacts.js 装配点 import，绝不回指（零环）。
import { FAVORITES_CHANGE_EVENT, FAV_STAR_PATH } from './canvasFavorites.js';
import { loadFavorites, isFavoritePath, toggleFavoritePath } from './canvasFavorites.js';
import { isFavorited } from './canvasFavoritesCore.js';
import { t } from './i18n.js';

/** item → 收藏目标映射（纯）。无 path 丢弃；title = name 或路径 basename（正反斜杠都认）；
 *  同 path 只出一条目标（去重在目标层收口）。跨机件存持久 pickup 路径（device/remotePath
 *  不入收藏身份——现有收藏存储 shape 只有 {path,title,savedAt}，pickup 是持久副本而非
 *  一次性 ticket；副本被 TTL 清扫后走收藏页既有「已失效」置灰链路）。 */
export function popFavoriteTargets(items) {
  const out = [];
  const seen = new Set();
  for (const item of items || []) {
    const path = item && typeof item.path === 'string' ? item.path : '';
    if (!path || seen.has(path)) continue;
    seen.add(path);
    const title = (item.name && String(item.name)) || path.split(/[\\/]/).filter(Boolean).pop() || path;
    out.push({ path, title });
  }
  return out;
}

/** 全/缺 收藏裁定（纯）：all = 全部条目已收藏；missing = 尚未收藏的目标（点击补齐腿）。 */
export function favoritePlanOfItems(list, targets) {
  const missing = targets.filter((tgt) => !isFavorited(list || [], tgt.path));
  return { all: missing.length === 0, missing };
}

/** 构建 footer 星标钮。装配点 = popArtifacts.buildMediaRowFooterBadge（只由
 *  buildPopArtifactRow 传 favTargets——用户自发媒体行不带星）。
 *  @param {Array<{path: string, name?: string}>} items Pop 交付条目
 *  @returns {HTMLButtonElement} `.msg-copy.msg-fav`（挂在 .duration-badge 内） */
export function createPopFavoriteStarButton(items) {
  const btn = document.createElement('button');
  btn.type = 'button';
  btn.className = 'msg-copy msg-fav';
  // 星形图标走 namespace SVG 构建（零裸 innerHTML，同 canvas 胶囊 cardPopIcon 口径）；
  // 描边/实心两态 = svg 呈现属性（fill:none + stroke）+ CSS .is-on 填充（canvasFavorites.css 同族）。
  const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
  svg.setAttribute('viewBox', '0 0 24 24');
  svg.setAttribute('aria-hidden', 'true');
  svg.setAttribute('fill', 'none');
  svg.setAttribute('stroke', 'currentColor');
  svg.setAttribute('stroke-width', '2');
  svg.setAttribute('stroke-linecap', 'round');
  svg.setAttribute('stroke-linejoin', 'round');
  const path = document.createElementNS('http://www.w3.org/2000/svg', 'path');
  path.setAttribute('d', FAV_STAR_PATH);
  svg.appendChild(path);
  btn.appendChild(svg);

  const targets = popFavoriteTargets(items);
  const sync = () => {
    const plan = favoritePlanOfItems(loadFavorites(), targets);
    // 单条目真值以 isFavoritePath 为准（与 canvas 胶囊同一读口）；plan.all 是同一
    // 判定的列表形——两者在全量一致时恒相等，这里以逐条读口为准。
    const all = targets.length > 0 && targets.every((tgt) => isFavoritePath(tgt.path));
    void plan;
    btn.classList.toggle('is-on', all);
    btn.setAttribute('aria-pressed', all ? 'true' : 'false');
    const label = t(all ? 'chat.popFav.remove' : 'chat.popFav.add');
    btn.title = label;
    btn.setAttribute('aria-label', label);
  };
  sync();
  // 收藏变化（本行点击 / canvas 胶囊 / 收藏页 / 另一端同步）→ 星态跟随；
  // 按钮离场即摘监听（防徽章随行替换后监听泄漏）。
  const onChange = () => {
    if (!btn.isConnected) { window.removeEventListener(FAVORITES_CHANGE_EVENT, onChange); return; }
    sync();
  };
  window.addEventListener(FAVORITES_CHANGE_EVENT, onChange);

  // 点击语义（设计默认，待作者确认）：亮 ⇒ 全部条目取消收藏；不亮 ⇒ 补齐全部缺失条目。
  // 写入口唯一 = toggleFavoritePath（每条目一条记录；重复收藏由 core 去重置顶，不产生第二条）。
  btn.addEventListener('click', (e) => {
    e.stopPropagation();
    const all = targets.length > 0 && targets.every((tgt) => isFavoritePath(tgt.path));
    const acting = all ? targets : targets.filter((tgt) => !isFavoritePath(tgt.path));
    for (const tgt of acting) toggleFavoritePath({ path: tgt.path, title: tgt.title });
    const nowOn = targets.length > 0 && targets.every((tgt) => isFavoritePath(tgt.path));
    sync();
    if (nowOn && !all) {
      // 点亮动效（重触发：先移再加 class，canvas 胶囊同款）。
      btn.classList.remove('is-pop');
      void btn.offsetWidth;
      btn.classList.add('is-pop');
    }
    // 轻提示一闪（canvas 胶囊同款键；一组一次，不逐条刷）。
    window.__showToast?.(t(nowOn ? 'canvas.fav.added' : 'canvas.fav.removed'), 'success');
  });

  return btn;
}
