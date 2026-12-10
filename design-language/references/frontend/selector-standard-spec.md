---
type: frontend-spec
status: active
---

# 全站选择器三类风格统一标准（多选 / 单级 / 多级）

> 裁定来源：2026-12-10 作者审阅 Canvas 项目过滤弹窗截图后下达统一标准令。
> 资产真源：`src/main/resources/web/js/components/standSelect.js` + `src/main/resources/web/css/standSelect.css` + `src/main/resources/web/css/glass.css` + `src/main/resources/web/js/dropdown.js`
> 自动化门禁：`node scripts/check-selector-standard.mjs`（`npm run check:selector-standard`），与 `scripts/check-select-unify.mjs`、`scripts/check-dropdown-single-control.mjs` 协同执行。

## 1. 三类选择器的唯一权威基准

全站所有值选择器（Value Selector）按交互形态分为三类，**严禁自造第 N 套私有风格**：

| 类别 | 权威视觉与交互基准 | 标准实现 / API | 严禁形态 |
|---|---|---|---|
| **多选（Multi-select）** | **Bot 选择项目**（`js/botMode.js`） | `createStandSelect({ multiple: true, clearable?, searchable?, ... })` / `createUiSelect({ multiple: true, ... })` | 弹出层/下拉内自造 `<input type="checkbox">` 列表、方框勾选墙（如 `.plugins-project-chip`）、自绘 popover |
| **单级选择（Single-select）** | **输入框（Composer）选择器**（`js/composerCapsules.js` 思考档位胶囊） | `createStandSelect({ multiple: false, ... })` / `createUiSelect`；既有原生 `<select>` 由 `dropdown.js` `startSelectEnhancer()` 自动收编为 `.nf-select` + `.stand-select-trigger` + `.stand-select-menu` | 右侧下拉箭头（`▾`/`▼`/`chevron-down`/`.stand-select-caret`）、私写 `cal-pill-listbox`/`search-filter-menu` 借壳 `.project-open-menu`、未登记的裸 `<select>` |
| **多级选择（Multi-level / Cascading select）** | **输入框（Composer）选择器**（`js/composerCapsules.js` 服务商 → 模型两级钻取） | `createStandSelect({ cascaded: true, options: [{ value, label, group }], ... })` 或 `.composer-model-menu` 同构两级钻取 | 侧向二级飞出子菜单、手风琴多级混排、自造分组折叠树充当下拉选择器 |

## 2. 唯一标准 DOM 结构与 CSS Class

### 2.1 触发器（Trigger）
- 标准结构：`div.stand-select-wrap`（全宽表单内加 `.is-full`）> `button.stand-select-trigger[aria-haspopup="listbox"][aria-expanded]` > `[span.stand-select-prefix]` + `span.stand-select-val`。
- 原生 `<select>` 收编结构：`div.nf-select`（`inline-grid` 栈）> `button.nf-select-trigger.stand-select-trigger` + `select.nf-select-native`（`opacity: 0; pointer-events: none; grid-area: 1 / 1`）。
- 样式单源：`css/standSelect.css`（`height: 24px`、`border-radius: var(--ds-radius-pill)`、`background: var(--ds-etched-bg)`、`border: 1px solid var(--ds-etched-border)`、**无下拉箭头**）。
- 多选摘要规则：0 项显示 `placeholder`；1–2 项显示 `A, B`；≥3 项显示 `A +N`。

### 2.2 弹出菜单（Popover Menu）
- 标准结构：`div.stand-select-menu[role="listbox"]`（挂载于 `document.body`，`position: fixed; z-index: 10001`；多选附加 `aria-multiselectable="true"`），经 `placeStandPopover` + `trackPopoverPosition` 定位与滚动跟随。
- 可选头部：`div.stand-select-menu-head` > `input.stand-select-search`（选项数超过 `searchThreshold` 时显示）+ `button.stand-select-clear`（`clearable && multiple` 时显示）。
- 选项行（`createStandMenuRow`）：`button.stand-select-item[role="option"][aria-selected]` > `span.stand-select-item-body`（`span.stand-select-item-name` + 可选 `span.stand-select-item-desc`）+ `[span.stand-select-item-mark]` + `[span.stand-select-check` `"✓"` `]`。
  - **多选 / 单级选中态**：`[aria-selected="true"]` 使用 `background: rgb(var(--sapphire) / 0.12); font-weight: 500;` 并在右侧展示 `.stand-select-check`（`✓`），**不使用 `<input type="checkbox">` 或方框边框**。
  - **多级钻取态**：一级分组行附加 `.stand-select-group-item`，右侧 `.stand-select-item-mark` 显示 `›`；点击进入二级后，顶部渲染 `button.stand-select-item.stand-select-back`（`← 分组名`），搜索时自动跨组平铺并展示 `div.stand-select-group` 分组标题。

## 3. 亮/暗双主题实底不透明规则（Solid Opaque Surface）

- `.stand-select-menu` 与 `.composer-model-menu` 在**亮/暗双主题、桌面端与手机端（`body.mobile-layer`）**均必须采用**实底不透明表面**，单源登记在 `src/main/resources/web/css/glass.css`：
  - `background: var(--ds-surface);`（亮主题 `#ffffff` / 暗主题 `#1c1f27`，alpha === 1）
  - `-webkit-backdrop-filter: none; backdrop-filter: none;`
  - `border: 1px solid var(--ds-border);`
  - `box-shadow: var(--cv-shadow);`
- 严禁对选择器弹出菜单使用半透明 `--glass-bg`（α ≈ 0.16）或叠层毛玻璃，防止底层文字、日历数字或表单标签透出导致重叠不可读。

## 4. 手机端 390px 零溢出与触控契约

- `placeStandPopover` 强制钳位：`maxWidth = Math.max(160, window.innerWidth - 16)`、`left >= 8` 且 `left + measuredW <= window.innerWidth - 8`，视口下方空间不足时自动上翻。
- `css/standSelect.css` 在 `body.mobile-layer` 下强制 `.stand-select-trigger` 与 `.stand-select-item` 满足 `min-height: var(--mtap)`（44px 触控热区），`.stand-select-menu` `max-height: min(360px, 65vh)`，选项名称 `.stand-select-item-name` 允许折行（`white-space: normal; overflow-wrap: anywhere`），保证 390×844 视口零横向溢出。

## 5. 明确豁免边界（Explicit Exemptions）

以下控件**不属于**本规范约束的三类值选择器下拉/弹层，保持既有契约，但不得作为新造私有值选择器的借口：
1. **命令/动作上下文菜单（Action Menu）**：右键上下文菜单（`.fm-context-menu`）、项目编辑器打开菜单（`.project-open-menu` / `.project-open-caret`）、消息/会话操作菜单等 `role="menu"` 动作列表。
2. **表单内联决策卡与布尔开关**：AskUser / Todo 决策卡内联选项组（`askTodoQuestion.js`、`todoAppleFace.js`、`scheduled-task.js`、`messages.js`、`chat.js`）以及独立布尔开关（`toggle.js`、`mcpCard.js` boolean 字段、`.daemon-autostart`）。
3. **设备状态切换器（`.dev-menu`）与顶栏权限切换器（`#bypass-menu`）**：带在线状态点、远端设备图标与底部说明栏的 `.dev-menu`（`explorer.js`、`projectTab.js`、`workspacePicker.js`）以及顶栏 `#bypass-menu`（`index.html`）属于专用状态浮层。

相关：[[ui-kit-spec]]、[[glass-spec]]、[[input-surface-spec]]、[[mobile-chrome-spec]]
