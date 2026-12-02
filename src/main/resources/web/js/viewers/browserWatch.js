// Ephemeral watch viewer: no frame, key, or ticket persistence. 支3（设计稿 §三）：
// 与接管签同一查看器的只读模式——画面台/缩放共用 browserTakeover.js 的骨架，
// 输入族不渲染（A4 前端半）；「接入接管」桥仅在途请求在场（A5）。
const disposers = new WeakMap();
export default {
  name: 'browser-watch', label: '浏览器围观', extensions: [], binary: false, priority: 0,
  render(pane, ctx) { disposers.set(pane, mountBrowserWatch(pane, ctx)); },
  dispose(pane) { disposers.get(pane)?.(); disposers.delete(pane); },
};
import { mountBrowserWatch } from './browserTakeover.js';
