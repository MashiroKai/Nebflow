import * as utils from './utils.js';

const allowed = Object.freeze(['parseVoice', 'stream', 'report', 'cache', 'security']);

/** Forward to the shared pipeline without allowing caller-provided render hooks.
 * @param {string} source
 * @param {{parseVoice?: boolean, stream?: boolean, report?: boolean, cache?: boolean, security?: 'default'|'external'}} options
 */
export function renderMarkdown(source, options = {}) {
  if (typeof source !== 'string') throw new TypeError('source must be a string');
  if (!options || typeof options !== 'object' || Array.isArray(options)) throw new TypeError('options must be an object');
  for (const key of Reflect.ownKeys(options)) {
    if (typeof key !== 'string' || !allowed.includes(key)) throw new TypeError(`unknown option: ${String(key)}`);
    if (typeof options[key] === 'function') throw new TypeError(`callback not allowed: ${key}`);
    if (key === 'security' ? !['default', 'external'].includes(options[key]) : typeof options[key] !== 'boolean') {
      throw new TypeError(`invalid option: ${key}`);
    }
  }
  const normalized = Object.freeze({ ...options });
  const forwarded = {};
  for (const key of ['stream', 'report', 'cache']) {
    if (Object.hasOwn(normalized, key)) forwarded[key] = normalized[key];
  }
  if (normalized.security === 'external') forwarded.safe = true;
  Object.freeze(forwarded);
  if (typeof utils.renderMarkdownWithMath !== 'function') {
    return source.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;').replace(/'/g, '&#39;');
  }
  return utils.renderMarkdownWithMath(source, normalized.parseVoice ?? true, forwarded);
}

if (typeof window !== 'undefined') window.renderMarkdown = renderMarkdown;
