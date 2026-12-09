import test from 'node:test';
import assert from 'node:assert/strict';
import {
  PIXEL_GRID_SIZE,
  PIXEL_PALETTE_PRESETS,
  createEmptyPixelGrid,
  avatarToPixelGrid,
  pixelGridToBotAvatar,
  generateRandomPixelGrid,
  exportPixelGridToPngDataUrl,
} from '../src/main/resources/web/js/botPixelAvatar.js';

test('createEmptyPixelGrid creates 12x12 null matrix', () => {
  const grid = createEmptyPixelGrid();
  assert.equal(grid.length, PIXEL_GRID_SIZE);
  assert.equal(grid[0].length, PIXEL_GRID_SIZE);
  assert.ok(grid.every((row) => row.every((cell) => cell === null)));
});

test('avatarToPixelGrid centers 7x7 preset into 12x12 grid and roundtrips', () => {
  const preset = {
    palette: ['#111827', '#FACC15'],
    pattern: [
      '0002000',
      '0022200',
      '0222220',
      '2212122',
      '2222222',
      '0222220',
      '0022200',
    ],
  };
  const grid = avatarToPixelGrid(preset, 12);
  assert.equal(grid.length, 12);
  // Row 0 of 7x7 sits at row 2, col 3 of 7x7 sits at col 5
  assert.equal(grid[2][5], '#FACC15');
  assert.equal(grid[5][4], '#111827');
  assert.equal(grid[0][0], null);

  const back = pixelGridToBotAvatar(grid);
  assert.equal(back.pattern.length, 12);
  assert.ok(back.palette.includes('#FACC15'));
  assert.ok(back.palette.includes('#111827'));
});

test('generateRandomPixelGrid produces symmetric non-empty 12x12 sprite', () => {
  const grid = generateRandomPixelGrid(12, () => 0.42);
  assert.equal(grid.length, 12);
  let filled = 0;
  for (let r = 0; r < 12; r++) {
    for (let c = 0; c < 12; c++) {
      assert.equal(grid[r][c], grid[r][11 - c], `symmetry mismatch at (${r},${c})`);
      if (grid[r][c]) filled++;
    }
  }
  assert.ok(filled >= 6, `expected symmetric sprite pixels, got ${filled}`);
  assert.ok(PIXEL_PALETTE_PRESETS.length >= 10);
});

test('exportPixelGridToPngDataUrl disables imageSmoothingEnabled and scales to 256x256', () => {
  const grid = createEmptyPixelGrid(12);
  grid[3][4] = '#EF4444';
  grid[3][7] = '#3B82F6';

  const calls = [];
  const fakeCreateCanvas = (w, h) => {
    const ctx = {
      imageSmoothingEnabled: true,
      fillStyle: '',
      clearRect: (...args) => calls.push({ op: 'clearRect', w, h, args }),
      fillRect: (...args) => calls.push({ op: 'fillRect', w, h, fillStyle: ctx.fillStyle, args }),
      drawImage: (...args) => calls.push({ op: 'drawImage', w, h, smoothing: ctx.imageSmoothingEnabled, args }),
    };
    return {
      width: w,
      height: h,
      getContext: () => ctx,
      toDataURL: (mime) => {
        calls.push({ op: 'toDataURL', w, h, mime });
        return `data:${mime};base64,MOCKPNG`;
      },
    };
  };

  const url = exportPixelGridToPngDataUrl(grid, 256, fakeCreateCanvas);
  assert.equal(url, 'data:image/png;base64,MOCKPNG');
  const drawOp = calls.find((c) => c.op === 'drawImage');
  assert.ok(drawOp);
  assert.equal(drawOp.smoothing, false, 'imageSmoothingEnabled must be false for crisp pixels');
  assert.equal(drawOp.w, 256);
  assert.equal(drawOp.h, 256);
  const fillOps = calls.filter((c) => c.op === 'fillRect');
  assert.equal(fillOps.length, 2);
  assert.deepEqual(fillOps[0].args, [6, 5, 1, 1]); // c+2=6, r+2=5
});
