// revealPath.js — 「在系统文件管理器里定位一个文件」的 REST 单点（前端半边）。
//
// canvas-reveal-in-finder 批（2026-11-19）把这套 fetch 逻辑写在 canvas.js 里；
// pop-file-card-ctx 批（2026-12-01，作者令「支持在所在设备的文件浏览器打开」）
// 把 Pop 文件卡的右键也接到同一端点 ⇒ 收敛为共享模块（判据的形状只有一份：
// 能力面 / 动作面 / 探测面三视图 + 失败文案映射全站各一份，canvas 页签与 Pop
// 文件卡同取）。canvas.js 改为 import 本模块（行为逐字不变）；popArtifacts.js
// 的卡片右键菜单经本模块发本机/远端两档动作。
//
// 后端契约（RevealPathRoutes.scala）：
//   GET  /api/reveal-path            → { supported, platform, target }
//   POST /api/reveal-path { path, device?, dryRun? }
//     · device 缺省 = 本机腿（argv 执行 / dryRun 只判不执行）；
//     · device 非空 = 远端腿（对端 RevealPathAction：共享白名单 + nf-file 判据 +
//       对端平台打开器）。失败回 { ok:false, code, error }，code 稳定：
//       peer-too-old / peer-unsupported（对端引擎过旧或无打开器——用户必须看见）、
//       peer-unresolved / peer-opener-failed / peer-failed、本机档
//       not-found / not-a-file / missing-path / path-refused。

import { t } from './i18n.js';
import { authHeaders } from './flowHelpers.js';

const REVEAL_ENDPOINT = '/api/reveal-path';

/** 引擎侧 target → i18n 键（引擎只有这三档；未知档回落 file-manager 文案）。 */
export const REVEAL_LABEL_KEY = {
  finder: 'canvas.revealInFinder',
  explorer: 'canvas.revealInExplorer',
  'file-manager': 'canvas.revealInFileManager',
};

/** @type {Promise<{supported: boolean, platform?: string, target?: string}>|null} */
let _revealCapability = null;   // 平台能力（进程内取一次；失败可重试）

/** 引擎侧平台能力（GET，无路径参数、零执行）。 */
export function revealCapability() {
  if (!_revealCapability) {
    _revealCapability = fetch(REVEAL_ENDPOINT, { headers: authHeaders() })
      .then((r) => (r && r.ok ? r.json() : { supported: false }))
      .then((c) => (c && c.supported ? c : { supported: false }))
      .catch(() => {
        _revealCapability = null;   // 引擎暂不可达：下一次开菜单再问，绝不当成「不支持」记住
        return { supported: false };
      });
  }
  return _revealCapability;
}

/** 服务端 code → 屏上文案（未知 code 用通用失败文案，绝不静默）。
 *  远端档（peer-*）逐档给「对端」语境的明确文案——对端引擎过旧/不支持绝不静默。 */
export function revealRefusalText(v) {
  const code = (v && v.code) || '';
  if (code === 'peer-too-old' || code === 'peer-unsupported') return t('chat.popRevealPeerUnsupported');
  if (code === 'peer-unresolved') return t('chat.popRevealPeerUnreachable');
  if (code === 'peer-opener-failed' || code === 'peer-failed') return t('chat.popRevealPeerFailed');
  if (code === 'not-found' || code === 'not-a-file' || code === 'missing-path') return t('canvas.revealMissing');
  if (code === 'path-refused') return t('canvas.revealRefused');
  return t('canvas.revealFailed');
}

/** 动作腿：POST { path, device? } ⇒ 引擎执行（argv、无 shell；远端档在对端执行）。
 *  失败一律可见（toast）。 */
export function revealNow(path, device) {
  fetch(REVEAL_ENDPOINT, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', ...authHeaders() },
    body: JSON.stringify(device ? { path, device } : { path }),
  })
    .then((r) => (r && r.json ? r.json() : { ok: false, code: 'bad-response' }))
    .then((v) => { if (!v || !v.ok) window.__showToast?.(revealRefusalText(v), 'error'); })
    .catch(() => window.__showToast?.(t('canvas.revealFailed'), 'error'));
}

/** 存在性探测（POST dryRun：服务端同一份判据，零执行零副作用；远端档探测在对端
 *  跑同一套闸）。 */
export function revealProbe(path, device) {
  return fetch(REVEAL_ENDPOINT, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', ...authHeaders() },
    body: JSON.stringify(device ? { path, device, dryRun: true } : { path, dryRun: true }),
  })
    .then((r) => (r && r.json ? r.json() : { ok: false, code: 'bad-response' }))
    .catch(() => ({ ok: false, code: 'network' }));
}
