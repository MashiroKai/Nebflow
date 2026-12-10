---
type: design-spec
status: active
---

# Canvas 通知与错误态统一规范（canvas-notice-spec）

本规范定义 Canvas 面板内一切通知、告警、降级提示与加载/渲染错误态的唯一呈现标准与静态门禁判据。

## 1. 唯一标准组件与宿主层

- **JS 单源**：`src/main/resources/web/js/canvasNotify.js`
  - 宿主层 `#canvas-notify-host`（`z-index: 40`，`pointer-events: none`），桌面挂载于 `#canvas-panel`，手机挂载于活动 `.mf-cv-host`。
  - 导出：`publish`、`dismiss`、`dismissKind`、`hasNotice`、`renderCanvasError`、`syncActivePane`、`geometrySnapshot`、`ensureHost`、`initCanvasNotify`。
- **CSS 单源**：`src/main/resources/web/css/canvasNotify.css`
  - 唯一形态：`.cnx-pill.nf-glass` 悬浮毛玻璃胶囊；`tone`（`error` / `warn` / `update` / `status` / `info` / `success`）只改变图标与描边语义，不另立卡片/红字形态。
- **顶部与底部避让**：
  - 顶槽 `.cnx-slot-top` 锚定 `--cnx-top-anchor`（由 `measureTopAnchor` 实测 `.canvas-header`、`#canvas-head-close`、`#deck-fab`、`.mf-strip`、`.mf-cv-toolbar` 底缘 + `8px` 呼吸缝）。
  - 底槽 `.cnx-slot-bottom` 锚定 `calc(var(--canvas-bottom-clearance, 0px) + var(--cnx-gap))`。
  - 非 `.canvas-tab-pane` 容器兜底时，`renderCanvasError` 复用 `buildPill` 落 `.cv-safe-pad.cnx-inline-wrap`，保证与顶栏零重叠。

## 2. 禁止事项（门禁 `scripts/check-canvas-notice-unify.mjs` 判据）

1. **CN1 · 单源基础设施完备**：`canvasNotify.js`、`canvasNotify.css` 与本规范必须在位并导出完整 API。
2. **CN2 · 彻底清退 `.canvas-error`**：全仓 `css/` 与 `js/` 禁止定义或使用 `.canvas-error`（包括 `css/split.css`、`js/fileViewers.js`、`js/progressPane.js`、`js/viewers/*`）。
3. **CN3 · 禁止绕过统一通知的私有报错与裸红字**：
   - Canvas 查看器（`js/viewers/*`）及渲染入口（`js/fileViewers.js`、`js/progressPane.js`、`js/canvas.js`、`js/plugins.js`）禁止向 `pane.innerHTML` / `pane.textContent` / `wrap.innerHTML` 直接写入 `Cannot display`、`Cannot play`、`No file path provided`、`Failed to render`、`Spreadsheet has no sheets` 或私有 `.notice-card`；必须统一调用 `renderCanvasError` 或 `publishCanvasNotice`。
   - Canvas 渲染/样式文件禁止硬编码报错红字（`color: red`、`#d93025`、`#ef4444`、`rgb(239, 68, 68)`、`var(--color-danger)`）。
4. **CN4 · 顶栏安全留白与语义对齐**：
   - PDF 加载占位 `.pdf-loading` 必须挂 `.cv-safe-pad` 与 `data-cv-hint="loading"`；
   - `cuWatch.js` 的 `.takeover-viewport` 必须挂 `canvas-viewer-safe-top`；
   - `plugins.js` 的 `plugins.loadFailed` 必须经 `renderCanvasError` 上报，禁止伪装为 `data-cv-hint="loading"`。

## 3. 关联规范

- `[[glass-spec]]`（`.nf-glass` 毛玻璃唯一配方）
- `[[panel-spec]]`（`.canvas-tab-pane` 与 `.canvas-header` 面板族）
- `[[design-tokens-ledger]]`（`--cv-safe-*` 与 `--ds-*` 令牌）
