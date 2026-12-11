# 桌面端 & 手机端统一 UI 组件库规范（UI Kit）

> 生效批次：`ui-kit-constraints-and-dropdown-fix-20261208`（2026-12-08）
> 资产真源：`src/main/resources/web/css/ui-kit.css` + `src/main/resources/web/js/uiKit.js` + `src/main/resources/web/js/components/standSelect.js`
> 自动化门禁：`node scripts/check-ui-kit.mjs`（`npm run check:ui-kit`，已接入 `npm run check:static` 与 `npm run check:frontend`）

## 1. 强制约束（Desktop 与 Mobile `body.mobile-layer` 同律）

0. **双端同交付硬约束（Desktop 与 Mobile 缺一不可）**：
   - 任何前端/UI 改动，**必须同时交付电脑端与手机端（`body.mobile-layer`）**——包括**代码适配**（双端布局、交互、样式均覆盖）与**交付验证**（Playwright 实拍截图与 DOM/几何读数必须同时包含电脑端与手机端，缺一不可；单端交付视为未完成）。
1. **面板结构与电脑端实底不透明**：
   - 所有新建或改造的面板、弹窗、抽屉、Sheet，统一使用 `createUiPanel` / `.ui-panel`（`.ui-panel--modal` / `.ui-panel--sheet`）+ `.ui-panel-header` + `.ui-panel-body` + `.ui-panel-fab-bar`，预留 `--cc-bottom-clearance` 与 `env(safe-area-inset-bottom)` 安全区。
   - **电脑端面板主体必须实底不透明（禁用透底毛玻璃）**：电脑端（`body:not(.mobile-layer)`）所有弹窗、浮层、抽屉、Sheet 与覆盖内容面板的**主体容器**（包括 `.ui-panel`、`#modal-box`、`#settings-modal`、`.cfg-modal`、`.flow-agent-modal`、`#secrets-modal`、`#social-modal`、`.mig-modal` 等，统一登记于 `css/glass.css` 桌面端实底规则）必须使用不透明实底色 `var(--ds-surface)`（亮 `#ffffff` / 暗 `#1c1f27`，alpha === 1）并声明 `backdrop-filter: none`，严禁半透明毛玻璃透出底层图文影响阅读。仅顶部悬浮圆钮（40×40 `×`/`<`）、居中标题胶囊、工具胶囊等小悬浮控件保留既有玻璃规范。
2. **主按钮（Primary）**：一律使用 `createUiButton({ variant: 'primary' })` / `.ui-btn-primary` / `.ui-pill-btn-primary` / `.ui-fab-primary`：
   - 造型：纯扁平全圆角（`border-radius: var(--ds-radius-pill)`）+ 蓝宝石蓝底 `rgb(var(--sapphire))` + 纯白文字 `#fff`，`box-shadow: none`。
   - **严禁**：亮/暗主题下出现白底黑字主按钮（`--btn-ink-bg`）、绿色主按钮或私写渐变/投影主按钮。
3. **悬浮按钮与连续按钮毛玻璃胶囊组（Pill Group · 强制纯图标）**：
   - **纯图标硬性约束（2026-12-08 作者令）**：所有面板悬浮按钮与悬浮胶囊内按钮（`.ui-fab`、`.ui-panel-fab-bar`、`.ui-pill-group`、`.stand-fab-group.is-pill`，桌面端与手机端统一）**必须是纯图标（SVG icon + `title`/`aria-label` 悬停提示），严禁在悬浮按钮或胶囊内显示可见文字**。`createUiPillGroup` 与 `createUiButton({ variant: 'pill'|'glass'|'icon' })` 默认只渲染图标并在缺省 `icon` 时直接抛错阻断。
   - 单个悬浮按钮使用 `.ui-btn-glass` / `.g2-fab` / `.ui-fab`，材质单源在 `src/main/resources/web/css/glass.css`（`var(--nf-glass-input-bg)` + `var(--nf-glass-input-filter)` + `1px solid var(--glass-border)`），禁止在业务 CSS 私写 `backdrop-filter`。
   - **同一行 2 个及以上连续相邻的悬浮/顶栏/面板头部/卡片角位图标或操作按钮，必须包裹在统一的圆角胶囊组容器内**（`createUiPillGroup` / `.ui-pill-group.nf-glass` / `.ui-pill-group--compact` 或 `mountCornerFabs` 生成的 `.stand-fab-group.is-pill`，详见 `action-pill-group-spec.md`），子按钮（`.ui-pill-btn` / `.stand-fab-pill-btn`）不得各自渲染独立圆形边框或分离胶囊，且容器与子按钮需声明 `overflow: visible` 以保证右上角数字角标不被裁切。
4. **下拉选框与全站三类选择器标准（见 `selector-standard-spec.md`）**：
   - **三类唯一权威基准**：**多选（Multi-select）** 统一采用 **Bot 选择项目** 风格（`createStandSelect({ multiple: true })`，右侧 `✓` 标记，禁 `<input type="checkbox">` 列表）；**单级选择（Single-select）** 与 **多级选择（Multi-level）** 统一采用 **输入框（Composer）** 选择器风格（无箭头极简胶囊 + 两级钻取）。
   - 一律使用 `createUiSelect`（`createStandSelect`）或原生单选 `<select>`（由 `dropdown.js` 自动收编），禁止私写 `position: fixed` 自定义 dropdown 弹层或借壳 `.project-open-menu`。
   - **弹出菜单实底不透明（亮/暗双主题 + 桌面/手机双端）**：`.stand-select-menu` 与 `.composer-model-menu` 统一在 `css/glass.css` 声明 `background: var(--ds-surface); backdrop-filter: none;`（亮 `#ffffff` / 暗 `#1c1f27`），严禁半透明透底。
   - **严禁右侧下拉箭头（No Chevron）**：对齐主会话输入框 `思考 · 最高` / `gemini-4-neon` 胶囊设计，`.stand-select-trigger` 内**禁止渲染任何下拉箭头图标、SVG 或箭头字符**（禁止 `createStandCaret` / `.stand-select-caret` / `chevron-down` / `▾` / `▼`），以极简全圆角胶囊（`border-radius: var(--ds-radius-pill)`）+ 可选 `prefix · value` 语义呈现，避免传统表单长条 select 的沉重感。
   - **原生支持分级选择（Cascaded Selection）**：含 `group` 分组的选项（如模型 `Provider → Model`）默认支持两级钻取（一级展示分组列表与已选计数，点击进入二级展示 `.stand-select-back` 返回行与该组选项，搜索时跨组平铺）。
   - 生命周期硬性要求：
     1. 任意祖先滚动容器 `scroll`（capture 阶段）或 `window.resize` / `ResizeObserver` 触发时，经 `trackPopoverPosition` + `requestAnimationFrame` 节流实时跟随触发器移动；触发器滚出滚动容器可视区或视口时自动收起。
     2. 点击弹层与触发器之外的任意位置、再次点击触发器、按 `Escape`、或所属面板关闭/卸载时，立即关闭并零残留。
5. **数字角标（极简纯绿无边框圆丸 · Unified Count Badge）**：
   - 全站所有数字计数角标（`.ds-count-badge`、`.nf-count-badge`、`.fm-row-badge`、`.activity-badge`、`.bot-pill-badge`、`.reminder-badge`、`.fm-archive-badge`、`body.mobile-layer .dock-badge.is-count`、`body.mobile-layer .mh-chrome-badge`）由 `css/design-system.css` + `css/stand-tokens.css`（`--badge-count-bg` / `--badge-count-fg`）单源承载，亮/暗双色一致。
   - **严禁边框与描边**：必须保持干净纯绿实心圆丸 + 白色加粗数字，**禁止任何 `border`（必须 `border: 0`）、`outline`（必须 `outline: none`）及模拟描边的 `box-shadow`（必须 `box-shadow: none`）**，不得以任何环形描边或阴影破坏纯色圆丸边缘。
6. **电脑端窗口关闭按钮（左上角 + Canvas 同款圆形毛玻璃 `×`）**：
   - **位置硬约束**：电脑端所有独立窗口、模态弹窗、侧边抽屉与浮层面板的关闭按钮**必须位于窗口左上角**（`.ui-panel-header` 最左侧 `order: -1`，或面板头部容器首位），不得放在标题右侧或底部代替顶部关闭钮。
   - **样式硬约束（1:1 对齐 Canvas `#canvas-head-close` / `.g2-fab`）**：统一使用 `createUiCloseButton(opts)` 或 `.ui-close-btn.nf-glass`：
     - 尺寸与圆角：`40×40px`（`var(--fab-size)`）、全圆角（`border-radius: var(--ds-radius-pill)`）、居中 `18×18px` SVG `×` 图标（`stroke-width: 2`）；
     - 材质与态：复用 `css/glass.css` `.stand-fab, .g2-fab, .ui-close-btn` 唯一真源（`var(--fab-glass-bg, var(--nf-glass-input-bg))`、`var(--fab-glass-filter, var(--nf-glass-input-filter))`、`1px solid var(--fab-glass-border, var(--glass-border))`、`var(--btn-shadow)` 及六态）。
   - **手机端隔离**：`body.mobile-layer` 下保持既有顶部返回键规范（`.mfs-back` / 胶囊返回），`.ui-close-btn` 自动隐藏（`display: none`）且动态构造时以 `!isMobileLayer()` 守卫。
   - **严禁**：电脑端窗口/弹层头部残留 `.ds-close-btn`（24×24 方形）或 `.panel-btn` 关闭钮。
7. **面板顶栏与顶部胶囊（Desktop + Mobile 统一设计逻辑）**：
   - 电脑端与手机端**共用同一套面板顶栏与顶部胶囊设计逻辑**，严禁做出“电脑端一套、手机端一套”的割裂面板：
     - **透明悬浮顶带**：顶栏为透明悬浮层，正文通过 `padding-top` 让位并从顶栏下方通顶滚动穿过（禁止实底横条或 `overflow: hidden` 截断滚动区，见 `mobile-chrome-spec.md` §3–§4）。
     - **左上角唯一圆形毛玻璃出口钮**：电脑端用 `.ui-close-btn.nf-glass`（`40×40` `×`，`order: -1`），手机端用 `.mobile-back-btn.g2-fab` / `.mfs-back.g2-fab`（`48×48` `←`），通过 `!isMobileLayer()` 互斥去重，不同时存在。
     - **居中共享毛玻璃标题胶囊**：统一使用 `.mobile-panel-capsule.nf-glass` / `.ui-panel-header` 标题样式（允许换行，禁 `ellipsis` 截断）；有次级分段切换时，居中悬浮于标题胶囊正下方（`.mobile-subpage-seg.nf-glass`）。
     - **右上角统一动作胶囊槽**：单颗动作钮走 `.g2-fab` / `.ui-btn-glass`；2–3 颗相邻动作必须合并为同一枚清透毛玻璃长胶囊（`createUiPillGroup` / `.ui-pill-group.nf-glass` 或 `mountCornerFabs` `.stand-fab-group.is-pill` / `.bot-topbar-pill`），且一律纯图标无文字。
8. **标准横向分段切换条（Segmented Switch Bar · 见 `segmented-switch-bar-spec.md`）**：
   - 以设置页服务商类型切换条（`#provider-type-tabs`）为唯一原型基准，统一抽象为 `.ui-seg-bar`（`.ui-seg-bar--inline` / `.ui-seg-bar--compact`）+ `.ui-seg-tab`（`css/ui-kit.css`）与 `createUiSegmentedBar` / `bindUiSegmentedBar` / `setUiSegmentedValue`（`js/uiKit.js`）。
   - 支持 `role="tablist"`/`tab`（`aria-selected`）与 `role="radiogroup"`/`radio`（`aria-checked`）双语义、内置 `ArrowLeft`/`ArrowRight`/`Home`/`End` 键盘导航与窄屏自动换行零溢出（`white-space: normal; overflow-wrap: anywhere;`），**严禁在业务模块私造平行分段切换条**。

## 2. 组件库 API / Class 速查

| 能力 | JS API（`js/uiKit.js`） | CSS Class（`css/ui-kit.css` + `css/glass.css`） |
|---|---|---|
| 统一面板 | `createUiPanel({ title, isMobile, onClose, actions, bodyNodes })` | `.ui-panel`, `.ui-panel--modal`, `.ui-panel--sheet`, `.ui-panel-header`, `.ui-panel-body`, `.ui-panel-fab-bar` |
| 主按钮 | `createUiButton({ label, variant: 'primary', onClick })` | `.ui-btn.ui-btn-primary`, `.ui-pill-btn-primary`, `.ui-fab-primary` |
| 次级/危险/图标钮 | `createUiButton({ variant: 'secondary' \| 'danger' \| 'icon' \| 'glass' })` | `.ui-btn-secondary`, `.ui-btn-danger`, `.ui-btn-icon`, `.ui-btn-glass` |
| 连续悬浮胶囊组 | `createUiPillGroup(items, { ariaLabel })` | `.ui-pill-group.nf-glass` + `.ui-pill-btn`（或 `.stand-fab-group.is-pill` + `.stand-fab-pill-btn`） |
| 统一单/多选下拉 | `createUiSelect(config)` / `trackUiPopover(...)` | `.stand-select-wrap`, `.stand-select-trigger`, `.stand-select-menu` |
| 统一数字角标 | — | `.ds-count-badge`, `.nf-count-badge`, `.fm-row-badge`, `.activity-badge`, `.bot-pill-badge`, `.reminder-badge`, `.fm-archive-badge`, `.dock-badge.is-count`, `.mh-chrome-badge`（`css/design-system.css`，无边框无描边） |
| 统一 Bot 身份胶囊 | `createBotIdentityPill`, `botIdentityPillHtml`, `hydrateBotIdentityPills`, `resolveBotIdentity`（`js/components/botIdentityPill.js`，见 `bot-identity-pill-spec.md`） | `.bot-identity-pill`, `.bot-identity-pill-av`, `.bot-identity-pill-name`（`css/botMode.css`） |
| 标准横向分段切换条 | `createUiSegmentedBar`, `bindUiSegmentedBar`, `setUiSegmentedValue`（`js/uiKit.js`，见 `segmented-switch-bar-spec.md`） | `.ui-seg-bar`, `.ui-seg-bar--inline`, `.ui-seg-bar--compact`, `.ui-seg-tab`（`css/ui-kit.css`） |

## 3. 全站面板与连续按钮合规盘点（由 `check-ui-kit.mjs` 持续审计）

- **已合规（Enforced）**：
  - Bot 资料卡（`js/botMode.js:openBotProfileModal`）：使用 `.ui-panel-fab-bar` + `createUiPillGroup`（`关闭`/`项目与模型` 毛玻璃胶囊 + `保存` 蓝宝石蓝主按钮）+ `createStandSelect`（跟随滚动与可靠关闭）。
  - Bot 顶栏胶囊（`#bot-topbar-pill` / `#bot-mobile-topbar-pill`）与主聊天顶栏（`#header-actions-pill`）：已使用 `.bot-topbar-pill` / `.header-actions-pill` 统一毛玻璃长胶囊包裹。
  - 角落悬浮多钮（`mountCornerFabs` in `js/mobile/panelHeader.js`）：2–3 颗自动合入 `.stand-fab-group.is-pill`。
  - 面板与卡片多按钮胶囊组（`action-pill-group-spec.md`）：侧边栏资源管理器 `.explorer-actions`、项目卡 `.project-card-actions`、叠卡 `.deck-card-actions`、待办头部 `.td-header-actions` 已统一收编至 `.ui-pill-group.ui-pill-group--compact` + `.ui-pill-btn`。
- **待后续逐批迁移（Legacy Inventory，门禁台账追踪中）**：
  - 画布左下角三颗独立圆钮（`.canvas-source-toggle` / `.canvas-ref-select` / `.canvas-find-toggle` in `js/viewers/shared.js` + `css/split.css`）：受 `check-canvas-buttons.mjs` 独立几何门禁锁定。
  - 传统模态底栏（`#modal-actions`, `#memory-modal-actions`, `#rules-modal-actions`, `.cfg-modal-actions`, `.mig-modal-actions`）：待逐批迁入 `createUiPanel` + `createUiPillGroup` + `.ui-btn-primary`。
