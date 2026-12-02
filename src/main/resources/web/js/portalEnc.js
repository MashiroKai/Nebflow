/**
 * portalEnc.js — B4（压缩降流量方案 B 批 2026-12-02，契约 v1.4 §2.5/§2.15/§4）
 * 面板解码侧单点：portal 帧族的 `enc: gzip` 解码 + 请求方能力声明。
 *
 * 设计口径（契约 v1.4）：
 *  - 帧面：`body_frame`（§2.5）与 `ws_data_frame`（§2.14）都按「整循环/整消息
 *    变换先行、切片只是 raw-byte」的纪律重组——拼接 seq 序载荷＝完整 gzip 成员流
 *    （RFC 1952），解压只发生在重组完成处，绝不逐帧；同循环 enc 必须一致，seq
 *    必须 0..n-1 严格递增，违规＝协议错（抛错，绝不喂半截数据）。
 *  - 帽（§4，实现常量与宿主两侧对齐）：压缩面累计 4 MiB、解压输出 4 MiB——超帽
 *    抛错（gzip 炸弹防线），不静默截断。
 *  - 协商（§2.15 v1.4 扩展）：请求方在 http_request 头声明
 *    `x-neblink-body-enc: gzip` ＝「最终消费者能解 gzip 循环」。运行环境没有
 *    DecompressionStream ⇒ [[bodyEncDeclaration]] 返回 null（不声明），整链回落
 *    v1.3 字节面，面板照常工作（协商向下兼容）。
 *
 * 本模块零依赖（不 import 任何仓内模块——静态环零增量），纯标准 API。
 * 判据：scripts/tests/portal-enc-decode.test.mjs（仓内 Playwright 喂假隧道帧）。
 */

/** 声明头名（与宿主桥 PortalTunnelBridge.BodyEncDeclarationHeader 同字面，契约 §2.15 v1.4）。 */
export const BODY_ENC_HEADER = 'x-neblink-body-enc';

/** 声明值（唯一 v1.4 值）。 */
export const BODY_ENC_VALUE = 'gzip';

/** 压缩面累计帽：4 MiB（契约 §4，与宿主解压帽取等）。 */
export const MAX_COMPRESSED_BYTES = 4 * 1024 * 1024;

/** 解压输出帽：4 MiB（契约 §4）。 */
export const MAX_DECOMPRESSED_BYTES = 4 * 1024 * 1024;

/**
 * 能力探测：本运行环境能否解 `enc: gzip`。
 * @returns {boolean} DecompressionStream 存在即视为可用（'gzip' 是规范格式）。
 */
export function supportsGzipDecompression() {
  return typeof DecompressionStream === 'function';
}

/**
 * 请求方声明（契约 §2.15 v1.4 扩展）：能力在 ⇒ 返回声明头（调用方拼进
 * http_request 头面）；能力不在 ⇒ null（不声明 ⇒ 宿主永不压该响应，向下兼容）。
 * @returns {{name: string, value: string} | null}
 */
export function bodyEncDeclaration() {
  if (!supportsGzipDecompression()) return null;
  return { name: BODY_ENC_HEADER, value: BODY_ENC_VALUE };
}

/**
 * 严格 base64（RFC 4648 §4 标准字母表）→ Uint8Array。atob 对非法字符抛
 * InvalidCharacterError ＝ 协议错面。
 * @param {string} b64
 * @returns {Uint8Array}
 */
export function base64ToBytes(b64) {
  const bin = atob(b64);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i += 1) out[i] = bin.charCodeAt(i);
  return out;
}

/**
 * gzip 解压（带输出帽）。无 DecompressionStream ⇒ 协议错（调用方应先声明能力）。
 * @param {Uint8Array} bytes
 * @param {number} cap
 * @returns {Promise<Uint8Array>}
 */
async function gunzipWithCap(bytes, cap) {
  if (!supportsGzipDecompression()) {
    throw new Error('portalEnc: DecompressionStream unavailable — caller must not have declared gzip');
  }
  const ds = new DecompressionStream('gzip');
  const src = new Blob([bytes]).stream().pipeThrough(ds);
  const reader = src.getReader();
  const parts = [];
  let total = 0;
  for (;;) {
    // eslint-disable-next-line no-await-in-loop
    const { done, value } = await reader.read();
    if (done) break;
    total += value.byteLength;
    if (total > cap) throw new Error(`portalEnc: decompressed output over cap (${total} > ${cap})`);
    parts.push(value);
  }
  const out = new Uint8Array(total);
  let off = 0;
  for (const part of parts) {
    out.set(part, off);
    off += part.byteLength;
  }
  return out;
}

/**
 * 重组并解码一个 body_frame / ws_data_frame 循环（契约 §2.5/§2.14 纪律）。
 *
 * @param {Array<{seq: number, more?: boolean, enc?: string, data: string | Uint8Array}>} frames
 *   线序帧组（seq 升序）；`data` 为 base64 字符串或已解码字节。
 * @param {{maxCompressedBytes?: number, maxDecompressedBytes?: number}} [opts]
 *   帽覆写（缺省 §4 参考值）。
 * @returns {Promise<Uint8Array>} 重组后的**未编码**字节（gzip 循环解压一次到位）。
 * @throws {Error} 协议错：seq 违规 / enc 混值 / enc 非法 / 累计超帽 / 解压失败 /
 *   解压超帽——调用方必须整循环丢弃，绝不渲染半截。
 */
export async function decodeBodyFrames(frames, opts = {}) {
  if (!Array.isArray(frames) || frames.length === 0) {
    throw new Error('portalEnc: empty cycle (a legal cycle carries at least one frame)');
  }
  const maxCompressed = opts.maxCompressedBytes ?? MAX_COMPRESSED_BYTES;
  const maxDecompressed = opts.maxDecompressedBytes ?? MAX_DECOMPRESSED_BYTES;

  // seq：0..n-1 严格递增（§2.5 in-cycle ordinal；违规＝流级违规面）。
  for (let i = 0; i < frames.length; i += 1) {
    const f = frames[i];
    if (!Number.isInteger(f.seq) || f.seq !== i) {
      throw new Error(`portalEnc: seq out of order (expected ${i}, got ${String(f.seq)})`);
    }
  }

  // enc：全循环钉定（缺字段 = none；混值/非法值＝协议错）。
  let enc = frames[0].enc ?? 'none';
  if (enc !== 'none' && enc !== 'gzip') {
    throw new Error(`portalEnc: invalid enc "${String(enc)}" (allowed: none | gzip)`);
  }
  for (const f of frames) {
    const other = f.enc ?? 'none';
    if (other !== enc) throw new Error(`portalEnc: enc mismatch within one cycle (pinned ${enc}, got ${other})`);
  }

  // 压缩面累计（帽内拼接——炸弹防线在解压之前先钳 wire 面）。
  const parts = [];
  let total = 0;
  for (const f of frames) {
    const chunk = typeof f.data === 'string' ? base64ToBytes(f.data) : f.data;
    total += chunk.byteLength;
    if (total > maxCompressed) {
      throw new Error(`portalEnc: compressed accumulation over cap (${total} > ${maxCompressed})`);
    }
    parts.push(chunk);
  }
  const encoded = new Uint8Array(total);
  let off = 0;
  for (const part of parts) {
    encoded.set(part, off);
    off += part.byteLength;
  }

  // 解压只在重组完成处一次（§2.5「never per frame」）。
  if (enc === 'none') return encoded;
  return gunzipWithCap(encoded, maxDecompressed);
}
