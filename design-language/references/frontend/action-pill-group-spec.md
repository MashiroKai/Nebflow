# 多按钮统一圆角胶囊组规范（Action Pill Group）

> 生效批次：`action-pill-group-standard-and-gate-20261210`（2026-12-10）
> 资产真源：`src/main/resources/web/css/ui-kit.css`（`.ui-pill-group` / `.ui-pill-group--compact` / `.ui-pill-btn`）+ `src/main/resources/web/css/glass.css`（单源毛玻璃/边框/投影）+ `src/main/resources/web/js/uiKit.js`（`createUiPillGroup`）
> 自动化门禁：`node scripts/check-action-pill-group.mjs`（`npm run check:action-pill-group`，已接入 `npm run check:static` 与 `npm run check:frontend`）

## 1. 三条硬规则（Desktop 与 Mobile `body.mobile-layer` 同律）

1. **相邻多图标操作按钮必须入胶囊组（`>= 2` 强制合并）**：
   - 任意工具栏、顶栏角位、面板头部、卡片角位或角落悬浮区，只要在同一行存在 **2 个及以上相邻的纯图标操作按钮**（icon-only action buttons），**必须**包裹在统一的圆角胶囊组容器内，严禁散装独立圆钮/方钮并排或无容器裸排。
   - **唯一标准容器与 API**：
     - 通用标准容器：`.ui-pill-group.nf-glass` / `.action-pill-group`（JS 动态创建优先调用 `createUiPillGroup(items, { ariaLabel, className })` 或视角角位挂载器 `mountCornerFabs`；密集面板/卡片头部使用 `.ui-pill-group.ui-pill-group--compact`）。
     - 已登记域胶囊容器（均在 `css/glass.css` 共享单源胶囊材质）：`.action-pill-group`、`.bot-topbar-pill`（`#bot-topbar-pill` / `#bot-mobile-topbar-pill`）、`.header-actions-pill`（`#header-actions-pill`）、`.stand-fab-group.is-pill`（`mountCornerFabs`）、`.canvas-zoom-bar`、`.ta-pill`。
   - **单钮退化与多钮合并**：同角位仅 **1 枚**可见按钮时，`mountCornerFabs`（`js/components/viewportFabs.js`）自动渲染标准圆形悬浮按钮（`.g2-fab.stand-fab--<corner>`）；当存在 **≥ 2 枚**可见按钮时自动收口合成为 `.stand-fab-group.is-pill.action-pill-group` 组合胶囊（胶囊内子按钮无独立圆形边框/背景边缘）。`.ui-pill-group` 在动态 1 颗按钮时同样退化为紧凑圆/胶囊单钮，无需调用方手写双份样式。

2. **纯图标 + 透明子钮 + 亮暗一致 + 角标不裁切**：
   - **纯图标**：胶囊组内操作按钮只放 SVG 图标 + `title`/`aria-label`，不放可见文字（`createUiPillGroup` 已在运行期校验）。
   - **子钮无独立外框**：子按钮（`.ui-pill-btn` / `.bot-pill-btn` / `.stand-fab-pill-btn` / `.td-hdr-btn` 等）常态必须 `border: 0; background: transparent; box-shadow: none; border-radius: var(--ds-radius-pill);`，仅在 `:hover` / `.active` / `[aria-pressed="true"]` 时呈现轻量态或主操作 `.ui-pill-btn-primary`（`rgb(var(--sapphire))`）。
   - **角标不裁切**：胶囊组容器（`.ui-pill-group` / `.bot-topbar-pill` / `.stand-fab-group.is-pill`）与子按钮（`.ui-pill-btn` / `.bot-pill-btn`）必须声明 `overflow: visible`，子按钮声明 `position: relative`，确保右上角数字角标（`.bot-pill-badge` 等）完整贴附图标右上不被容器裁切。
   - **亮/暗双主题与实底面板兼容**：悬浮/顶栏胶囊走 `css/glass.css` 单源 `--fab-glass-bg` / `--nf-glass-input-bg` + `--fab-glass-border` / `--glass-border`；实底面板/卡片头部内的 `.ui-pill-group--compact` 使用 `--ds-control-bg` 与 `1px solid var(--ds-border)`（`backdrop-filter: none`），亮/暗主题均保持清晰边界与高对比。

3. **明确豁免边界（防止误报）**：
   以下场景**不属于**工具栏/角位多图标胶囊组，门禁予以明确豁免：
   - **主导航轨与底部 Tab Bar**：桌面端垂直活动栏 `#activity-bar`、手机端底部导航栏 `#mobile-dock`。
   - **列表/表格行内单行操作**：如 `.bg-row-actions`、`.ds-btn-row--icon`、`.daemon-actions`、`.reminder-row` 等随每行数据重复的操作组。
   - **输入区/编辑区功能键**：如主会话 `#input-bar`、`.dropbox-input-bar`、`.ask-send` / `.ask-stop`、富文本格式化条 `.mail-toolbar`。
   - **内联查找/导航步进器**：配对输入框或页码计数器的步进控制（`.nf-findbar`、`.lt-toolbar`、`.nf-dv-subbar-nav`、`.epub-reader-nav`、`.epub-anno-bar`）。
   - **Canvas 底角多钮全面收编（2026-12-11 升级）**：Canvas 任意视图（Markdown / HTML / PDF / Office 等）底角同侧出现 `> 1` 颗按钮时（含左下 `.canvas-bl-group` 的源码/引用/查找，与右下 `.stand-fab-group--br` 的批注列表/Note/Ask），**必须**收编为统一圆角胶囊组（`.stand-fab-group.is-pill.action-pill-group`，无内圆边），严禁散落独立圆形按钮；手机端底角单侧上限 `<= 3` 颗，保持左右平衡，且与居中 `.mf-dots` 严格零碰撞、零重叠。

## 2. 全站已落地胶囊组与迁移台账

- **聊天顶栏（桌面 + 手机）**：`#bot-topbar-pill` / `#bot-mobile-topbar-pill`（`.bot-topbar-pill`，含搜索 / 自动任务 / 后台智能体 3 图标 + `.bot-pill-badge`）、`#header-actions-pill`（`.header-actions-pill`）。
- **角落悬浮与模态底栏**：`mountCornerFabs`（`.stand-fab-group.is-pill`）、`createUiPillGroup`（Bot 资料卡、Live Browser 接管/围观 `.live-viewer-pills`）。
- **本批巡检整改落盘**：
  - 侧边栏资源管理器顶栏 `.explorer-actions`（`index.html` + `css/split.css`）→ `.ui-pill-group.ui-pill-group--compact` + `.ui-pill-btn`。
  - 项目卡片头部动作 `.project-card-actions`（`js/projectTab.js` + `css/gitViz.css` + `css/projectPanel.css`）→ `.ui-pill-group.ui-pill-group--compact` + `.ui-pill-btn`。
  - 画布叠卡右上角动作 `.deck-card-actions`（`js/canvas.js` + `css/split.css`）→ `.ui-pill-group.ui-pill-group--compact.nf-glass` + `.ui-pill-btn`。
  - 待办面板头部动作 `.td-header-actions`（`js/todoTilesPanel.js` + `css/todo-v2.css`）→ `.ui-pill-group.ui-pill-group--compact` + `.ui-pill-btn`。
- **2026-12-10 视角悬浮按钮与自动胶囊批次（`panel-standard-viewport-fab-capsule`）**：
  - 抽离跨端单源视角悬浮按钮挂载器 `js/components/viewportFabs.js`（`mountCornerFabs`，`js/mobile/panelHeader.js` 同源重导出），单钮呈 `.g2-fab.stand-fab--<corner>`、≥2 钮自动合成为 `.stand-fab-group.is-pill.action-pill-group`。
  - 后台智能体浮层右上角 `.bgagent-header-actions`（`js/bgAgentPopup.js`，详情 + 展开双钮）→ `.ui-pill-group.nf-glass.action-pill-group` + `.ui-pill-btn`。
  - 密钥管理面板 `#secrets-modal` / `#secrets-overlay`（`js/secretsPanel.js` + `css/secrets.css`）→ 桌面与手机端双端挂载右上刷新 + 右下新建视角悬浮按钮，列表底部增加 FAB 避让净空。
  - 画布右上角控制区 `#canvas-tr-pill`（`js/canvas.js`）与手机画布右上角 `.mf-cv-tr-pill`（`js/mobile/navController.js`）→ 统一纳入 `.action-pill-group`。

## 3. 门禁校验边界

`scripts/check-action-pill-group.mjs` 负责强制守卫：
1. `action-pill-group-spec.md`、`css/ui-kit.css`（`.ui-pill-group`、`--compact`、`.ui-pill-btn`、`overflow: visible`、`border: 0`）、`css/glass.css` 与 `js/uiKit.js`（`createUiPillGroup`）单源完整；
2. `index.html` 与 `src/main/resources/web/js/` 中所有已收编的工具栏/面板头部/卡片角位（`.explorer-actions`、`.td-header-actions`、`.project-card-actions`、`.deck-card-actions`、`#bot-topbar-pill`、`#header-actions-pill`）必须携带标准胶囊组类且禁止退回散装裸钮；
3. `src/main/resources/web/js/` 中禁止新增未包裹在标准胶囊组内的 `>= 2` 相邻纯图标工具栏/头部按钮组（豁免项显式列出）。
