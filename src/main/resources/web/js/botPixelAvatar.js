export const PIXEL_GRID_SIZE = 12;

export const PIXEL_PALETTE_PRESETS = [
  '#111827', // Ink Black
  '#FFFFFF', // White
  '#6B7280', // Slate
  '#EF4444', // Red
  '#F97316', // Orange
  '#FACC15', // Yellow
  '#22C55E', // Green
  '#14B8A6', // Teal
  '#38BDF8', // Sky
  '#3B82F6', // Blue
  '#6366F1', // Indigo
  '#A855F7', // Purple
  '#EC4899', // Pink
  '#92603A', // Brown
];

/**
 * Create an empty size x size grid of `null` (transparent) cells.
 * @param {number} [size]
 * @returns {(string | null)[][]}
 */
export function createEmptyPixelGrid(size = PIXEL_GRID_SIZE) {
  return Array.from({ length: size }, () => Array.from({ length: size }, () => null));
}

/**
 * Convert a BotAvatar (`{ color, pattern, palette }`) to a size x size hex color grid.
 * Supports both 7x7 presets (centered) and size x size patterns.
 * @param {any} avatar
 * @param {number} [size]
 * @returns {(string | null)[][]}
 */
export function avatarToPixelGrid(avatar, size = PIXEL_GRID_SIZE) {
  const grid = createEmptyPixelGrid(size);
  if (!avatar || !Array.isArray(avatar.pattern) || !avatar.pattern.length) return grid;

  const fallbackColor = (typeof avatar.color === 'string' && avatar.color.trim()) ? avatar.color.trim() : '#6366F1';
  const palette = Array.isArray(avatar.palette)
    ? avatar.palette.filter((c) => typeof c === 'string' && c.trim()).slice(0, 9)
    : [];
  const srcRows = avatar.pattern.length;
  const srcCols = Math.max(...avatar.pattern.map((r) => String(r || '').length), srcRows);
  const rowOffset = srcRows < size ? Math.floor((size - srcRows) / 2) : 0;
  const colOffset = srcCols < size ? Math.floor((size - srcCols) / 2) : 0;

  for (let r = 0; r < Math.min(srcRows, size); r++) {
    const row = String(avatar.pattern[r] || '');
    for (let c = 0; c < Math.min(row.length, size); c++) {
      const ch = row[c];
      if (ch >= '1' && ch <= '9') {
        const idx = Number(ch) - 1;
        const hex = (palette.length ? palette[idx] : null) || fallbackColor;
        const tr = r + rowOffset;
        const tc = c + colOffset;
        if (tr >= 0 && tr < size && tc >= 0 && tc < size) {
          grid[tr][tc] = hex;
        }
      }
    }
  }
  return grid;
}

/**
 * Convert a hex color grid back into a BotAvatar object (`{ color, pattern, palette }`).
 * Note: BotStore palette stores up to 9 distinct colors; extra colors map to nearest slot
 * in BotAvatar SVG fallback while full RGB fidelity is preserved in the exported PNG.
 * @param {(string | null)[][]} grid
 * @returns {{ color: string, pattern: string[], palette: string[] }}
 */
export function pixelGridToBotAvatar(grid) {
  const palette = [];
  const colorMap = new Map();
  const pattern = grid.map((row) =>
    row.map((cell) => {
      if (!cell || typeof cell !== 'string') return '0';
      const norm = cell.trim();
      if (!norm) return '0';
      let digit = colorMap.get(norm);
      if (!digit) {
        if (palette.length < 9) {
          palette.push(norm);
          digit = String(palette.length);
          colorMap.set(norm, digit);
        } else {
          digit = '1';
        }
      }
      return digit;
    }).join(''),
  );
  return {
    color: palette[0] || '#111827',
    pattern,
    palette,
  };
}

/**
 * Generate a symmetric procedural pixel-art sprite for quick base/tweaking.
 * @param {number} [size]
 * @param {() => number} [rng]
 * @returns {(string | null)[][]}
 */
export function generateRandomPixelGrid(size = PIXEL_GRID_SIZE, rng = Math.random) {
  const grid = createEmptyPixelGrid(size);
  const bodyColors = PIXEL_PALETTE_PRESETS.filter((c) => c !== '#111827' && c !== '#FFFFFF');
  const mainColor = bodyColors[Math.floor(rng() * bodyColors.length)] || '#6366F1';
  let accentColor = bodyColors[Math.floor(rng() * bodyColors.length)] || '#38BDF8';
  if (accentColor === mainColor) {
    accentColor = bodyColors[(bodyColors.indexOf(mainColor) + 3) % bodyColors.length] || '#FACC15';
  }
  const eyeColor = '#111827';
  const half = Math.ceil(size / 2);

  for (let r = 1; r < size - 1; r++) {
    for (let c = 1; c < half; c++) {
      const distFromCenter = Math.abs(c - (size - 1) / 2) / (size / 2);
      const vertFactor = r >= 2 && r <= size - 3 ? 0.72 : 0.35;
      const prob = vertFactor * (1 - distFromCenter * 0.45);
      if (rng() < prob) {
        const useAccent = (r >= Math.floor(size * 0.55) && rng() < 0.4) || rng() < 0.18;
        const color = useAccent ? accentColor : mainColor;
        grid[r][c] = color;
        grid[r][size - 1 - c] = color;
      }
    }
  }

  // Ensure symmetric eyes for friendly Bot look
  const eyeRow = Math.floor(size * 0.38);
  const eyeCol = Math.max(2, Math.floor(size * 0.3));
  grid[eyeRow][eyeCol] = eyeColor;
  grid[eyeRow][size - 1 - eyeCol] = eyeColor;
  // Ensure surrounding head pixels exist around eyes
  if (!grid[eyeRow - 1][eyeCol]) {
    grid[eyeRow - 1][eyeCol] = mainColor;
    grid[eyeRow - 1][size - 1 - eyeCol] = mainColor;
  }
  if (!grid[eyeRow][eyeCol - 1]) {
    grid[eyeRow][eyeCol - 1] = mainColor;
    grid[eyeRow][size - eyeCol] = mainColor;
  }
  return grid;
}

/**
 * Export a pixel grid to a crisp, unblurred PNG dataUrl (imageSmoothingEnabled = false).
 * Adds a 2-pixel transparent margin around the grid so circular avatar crops never clip edges.
 * @param {(string | null)[][]} grid
 * @param {number} [outSize]
 * @param {(w: number, h: number) => HTMLCanvasElement} [createCanvas]
 * @returns {string}
 */
export function exportPixelGridToPngDataUrl(grid, outSize = 256, createCanvas = null) {
  const n = Array.isArray(grid) && grid.length ? grid.length : PIXEL_GRID_SIZE;
  const pad = 2;
  const logicalSize = n + pad * 2;
  const mk = createCanvas || ((w, h) => {
    const c = document.createElement('canvas');
    c.width = w;
    c.height = h;
    return c;
  });

  const small = mk(logicalSize, logicalSize);
  const sctx = small.getContext('2d');
  if (!sctx) throw new Error('Canvas 2D context unavailable');
  sctx.clearRect(0, 0, logicalSize, logicalSize);
  for (let r = 0; r < n; r++) {
    const row = grid[r];
    if (!Array.isArray(row)) continue;
    for (let c = 0; c < n; c++) {
      const hex = row[c];
      if (hex) {
        sctx.fillStyle = hex;
        sctx.fillRect(c + pad, r + pad, 1, 1);
      }
    }
  }

  const out = mk(outSize, outSize);
  const octx = out.getContext('2d');
  if (!octx) throw new Error('Canvas 2D context unavailable');
  octx.clearRect(0, 0, outSize, outSize);
  octx.imageSmoothingEnabled = false;
  octx.drawImage(small, 0, 0, outSize, outSize);
  return out.toDataURL('image/png');
}
