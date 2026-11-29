// canvasPath.js — Pure canonical file-identity helpers for Canvas tab deduplication.
// Zero DOM / WS / storage dependencies so Node unit tests can import it directly.

/** Normalize dot segments (`.` and `..`) in a slash-separated path while
 *  preserving the given root prefix (e.g. `d:/`, `//server/share/`, or `/`). */
function normalizeSegments(prefix, rest) {
  const parts = rest.split('/');
  const out = [];
  for (const part of parts) {
    if (!part || part === '.') continue;
    if (part === '..') {
      if (out.length > 0) out.pop();
      continue;
    }
    out.push(part);
  }
  return prefix + out.join('/');
}

/** Normalize an explicit Windows path (drive-letter, `\\?\` / `//?/` extended,
 *  or UNC `\\server\share`) to a canonical lowercase forward-slash form.
 *  Returns null for POSIX paths, relative paths, and `~` paths so remote
 *  POSIX paths are never folded by Windows rules. */
export function normalizeWindowsPath(raw) {
  if (typeof raw !== 'string') return null;
  let s = raw.trim();
  if (!s) return null;

  // Extended UNC: //?/UNC/server/share/... or \\?\UNC\server\share\...
  const extUnc = s.match(/^(?:\/\/\?\/|\\\\\?\\)UNC[\\/](.*)$/i);
  if (extUnc) {
    s = '\\\\' + extUnc[1];
  } else {
    // Extended drive path: //?/D:/... or \\?\D:\...
    const extDrive = s.match(/^(?:\/\/\?\/|\\\\\?\\)([a-zA-Z]:[\\/].*)$/);
    if (extDrive) s = extDrive[1];
  }

  // Standard Windows drive path: D:\... or D:/...
  if (/^[a-zA-Z]:[\\/]/.test(s)) {
    const slashed = s.replace(/\\/g, '/').toLowerCase();
    const prefix = slashed.slice(0, 3); // e.g. "d:/"
    return normalizeSegments(prefix, slashed.slice(3));
  }

  // Standard UNC path: \\server\share\... (require backslash form or explicit UNC)
  if (/^\\\\[^\\/]+[\\/][^\\/]+/.test(s)) {
    const slashed = s.replace(/\\/g, '/').toLowerCase();
    const parts = slashed.slice(2).split('/').filter(Boolean);
    if (parts.length < 2) return null;
    const prefix = `//${parts[0]}/${parts[1]}/`;
    const body = normalizeSegments(prefix, parts.slice(2).join('/'));
    return parts.length === 2 ? `//${parts[0]}/${parts[1]}` : body;
  }

  return null;
}

/** Normalize a POSIX absolute path (preserving case). Returns null if not `/...`. */
export function normalizePosixPath(raw) {
  if (typeof raw !== 'string') return null;
  const s = raw.trim();
  if (!s.startsWith('/')) return null;
  // Do not treat extended Windows paths as POSIX.
  if (/^\/\/\?\//.test(s)) return null;
  const norm = normalizeSegments('/', s.slice(1));
  return norm || '/';
}

/** Compute a canonical file identity key `(device, canonicalPath)` for Canvas
 *  tab deduplication. Returns `''` when `absPath` is empty or not an absolute
 *  path (e.g. relative paths or unexpanded `~/...`), so unrelated relative
 *  paths are never merged blindly. */
export function canonicalFileKey(absPath, device = '') {
  if (typeof absPath !== 'string') return '';
  const raw = absPath.trim();
  if (!raw) return '';

  const dev = typeof device === 'string' ? device.trim() : '';
  const win = normalizeWindowsPath(raw);
  const norm = win !== null ? win : normalizePosixPath(raw);
  if (!norm) return '';

  return dev ? `device:${dev}\0${norm}` : `local\0${norm}`;
}
