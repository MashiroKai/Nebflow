// session-rail.mjs — shared session establishment for the browser e2e faces.
//
// Stage D (phase 4) retired the URL token rail, so a browser page can no
// longer pick a credential out of the URL. The one browser-reachable
// establishment path is the console-ticket chain (the same one
// tests/session-rail.spec.mjs pins):
//   POST /api/auth/console-ticket   Authorization: Bearer <file token>
//     -> { ticket }  (one-time, ~40 chars)
//   GET  /?ticket=<ticket>          -> 303 + HttpOnly session cookie
// After the landing the page authenticates through the session cookie —
// same-origin fetches and the /ws handshake ride it automatically.

import { mintConsoleTicket } from '../harness/isolated-browser.mjs';

/**
 * 铸票 + 落票据 cookie。铸票用 [[mintConsoleTicket]]（**单一实现**，缺陷 4 同批
 * 2026-12-11）：本文件原先自带一份 `fetch('/api/auth/console-ticket')` 单次调用，
 * 网关预热期必吃 503 `{"phase":"warming"}` 并直接抛 —— 于是每个走本 helper 的
 * spec 都各自在预热窗口随机红（取证装置另抄一份重试循环 = 第三实现）。
 * 预热是启动面的正常阶段：重试策略只在 mintConsoleTicket 里维护一次。
 */
export async function establishSession(base, token, page, { waitUntil = 'load' } = {}) {
  const root = base.replace(/\/$/, '');
  const { ticket } = await mintConsoleTicket({ baseUrl: root, token });
  if (typeof ticket !== 'string' || ticket.length < 20) {
    throw new Error(`console-ticket mint returned no usable ticket: ${String(ticket).slice(0, 120)}`);
  }
  await page.goto(`${root}/?ticket=${encodeURIComponent(ticket)}`, { waitUntil });
}
