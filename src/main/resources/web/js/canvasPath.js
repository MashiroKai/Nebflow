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

/** True when a path carries `.` / `..` as whole segments. Such spellings are
 *  lexically foldable but NOT identity-trustworthy without filesystem truth:
 *  a reparse point (NTFS junction / symlink) sitting in a folded-away segment
 *  can make the spelling resolve to a DIFFERENT file than the fold target
 *  (junction traversal differs per device/platform — e.g. POSIX `symlink/..`
 *  resolves against the target directory). Used by the tab identity layer and
 *  the file-read flight layer so ambiguous spellings never reuse another
 *  path's tab or content; reads always go out on the original spelling. */
export function hasAmbiguousDotSegments(raw) {
  return typeof raw === 'string' && /(^|[\\/])\.\.?($|[\\/])/.test(raw.trim());
}

/** Compute a canonical file identity key `(device, canonicalPath)` for Canvas
 *  tab deduplication. Returns `''` when `absPath` is empty, not an absolute
 *  path (e.g. relative paths or unexpanded `~/...`), or carries ambiguous
 *  `.` / `..` dot segments — so unrelated relative paths are never merged
 *  blindly and dot-segment spellings are never reused across paths. */
export function canonicalFileKey(absPath, device = '') {
  if (typeof absPath !== 'string') return '';
  const raw = absPath.trim();
  if (!raw) return '';
  // 边界修复（#3380 复验 Junction 反例）：含 `.` / `..` 点段的拼写不做词法折叠
  // 身份 —— reparse point 可能让该拼写经实际文件读取得到与折叠目标不同的文件，
  // 无可信文件身份时禁止跨路径复用标签或内容。已验证安全的普通 Windows 变体
  // （大小写 / 斜杠 / `\\?\` `//?/` 扩展前缀，同设备、不含点段）仍照常折叠；
  // 原路径读取口径不变，未知设备与 POSIX/UNC 形态不猜。
  if (hasAmbiguousDotSegments(raw)) return '';

  const dev = typeof device === 'string' ? device.trim() : '';
  const win = normalizeWindowsPath(raw);
  const norm = win !== null ? win : normalizePosixPath(raw);
  if (!norm) return '';

  return dev ? `device:${dev}\0${norm}` : `local\0${norm}`;
}

/** Normalize a workspace or file path for project prefix matching.
 *  Handles Windows drive/UNC/extended paths (case-insensitive, backslash->slash)
 *  and POSIX paths (case-sensitive), stripping trailing slashes except root. */
export function normalizeWorkspacePath(raw) {
  if (typeof raw !== 'string') return '';
  const trimmed = raw.trim();
  if (!trimmed) return '';
  const win = normalizeWindowsPath(trimmed);
  let norm = win !== null ? win : normalizePosixPath(trimmed);
  if (!norm) return '';
  if (norm.length > 1 && norm.endsWith('/') && !/^[a-z]:\/$/.test(norm)) {
    norm = norm.slice(0, -1);
  }
  return norm;
}

/** Match a file path against mounted projects' workspace prefixes.
 *  Picks the longest matching workspace boundary; returns project.name or null. */
export function matchProjectByPath(rawPath, projects) {
  const normPath = normalizeWorkspacePath(rawPath);
  if (!normPath || !Array.isArray(projects) || projects.length === 0) return null;
  let bestName = null;
  let bestLen = -1;
  for (const p of projects) {
    if (!p || typeof p.name !== 'string' || !p.name.trim()) continue;
    if (p.unmounted || p.archived || p.mounted === false) continue;
    const normWs = normalizeWorkspacePath(p.workspace);
    if (!normWs) continue;
    const prefix = normWs.endsWith('/') ? normWs : `${normWs}/`;
    if (normPath === normWs || normPath.startsWith(prefix)) {
      if (normWs.length > bestLen) {
        bestLen = normWs.length;
        bestName = p.name.trim();
      }
    }
  }
  return bestName;
}
