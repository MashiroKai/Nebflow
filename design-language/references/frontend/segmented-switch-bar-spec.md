# 标准横向分段切换条规范（Segmented Switch Bar）

> 生效批次：`feat/segmented-switch-bar-standard-20261211`（2026-12-11）
> 资产真源：`src/main/resources/web/css/ui-kit.css`（`.ui-seg-bar` / `.ui-seg-bar--inline` / `.ui-seg-bar--compact` / `.ui-seg-tab`）+ `src/main/resources/web/js/uiKit.js`（`createUiSegmentedBar` / `bindUiSegmentedBar` / `setUiSegmentedValue`）
> 原型出处：设置页服务商类型切换条（`src/main/resources/web/js/sidebar/providerPanel.js` `#provider-type-tabs` `.nf-ptabs` / `.nf-ptab` + `src/main/resources/web/css/sidebar.css`）
> 自动化门禁：`node scripts/check-segmented-switch-bar.mjs`（`npm run check:segmented-switch-bar`，已接入 `npm run check:static` 与 `npm run check:frontend`）

## 1. 适用场景与边界

1. **适用场景**：在同一面板、弹窗或页面区域内，需要在 **2–5 个互斥视图、维度、范围或配置域** 之间横向切换时（如设置页服务商类型 `LLM / Image Generation`、个人资料与记忆 `User.md / Memory.md`、Bot 创建头像方式 `像素画板 / 上传图片`、Token 用量统计时间范围与维度 `1d/1w/1m/3m` / `total/model/agent` / `cost/hitRate`、变更队列视图/证据切换等），统一使用标准横向分段切换条。
2. **禁止私造平行切换条**：所有新增或改造的横向分段切换条**必须**使用 `.ui-seg-bar` + `.ui-seg-tab`（JS 动态创建优先调用 `createUiSegmentedBar`，已有 DOM 结构调用 `bindUiSegmentedBar` / `setUiSegmentedValue`），严禁在业务 CSS/JS 中私造平行轨道/激活态样式（如 `.spm-tabs` / `.ud-sranges` / `.bot-create-avatar-tabs` / `.cq-tabs` 等独立视觉定义）。
3. **不适用（豁免边界）**：
   - **动作工具栏 / 连续纯图标操作按钮**：必须使用 `.ui-pill-group`（见 `action-pill-group-spec.md`）。
   - **主导航栏 / 移动端底栏 / 卡片条**：`#mobile-dock`、`.mf-strip`（路由导航，非内容视图分段切换）。
   - **移动端顶部悬浮毛玻璃副导航胶囊**：`.mobile-subpage-seg`、`.cfp-tabs`、`.v2-seg-bar`、移动端 `.memory-tabs`（归属 `mobile-chrome-spec.md` 与 `css/glass.css` 悬浮玻璃规范）。
   - **传统下划线分类标签**：`.search-tabs`（搜索分类条）、`.merged-tabs` / 桌面 `.memory-tabs`（受 `button-row-baseline.json` 既有基线约束）。

## 2. DOM、ARIA 与键盘契约

| 语义模式 | 容器属性 | 选项属性 | 状态同步 |
|---|---|---|---|
| **视图/面板切换（默认）** | `.ui-seg-bar` + `role="tablist"` + `aria-label` | `<button type="button" class="ui-seg-tab" role="tab">` | `aria-selected="true" \| "false"` + `tabindex="0" \| "-1"` |
| **互斥选项组（维度/模式）** | `.ui-seg-bar` + `role="radiogroup"` + `aria-label` | `<button type="button" class="ui-seg-tab" role="radio">` | `aria-checked="true" \| "false"` + `tabindex="0" \| "-1"` |

- **键盘导航（强制）**：由 `bindUiSegmentedBar` 统一提供 `ArrowLeft` / `ArrowRight` 循环切换、`Home` / `End` 跳首末项（自动跳过 `disabled` / `[aria-disabled="true"]` 项），焦点与选中态同步移动。
- **状态同步**：切换选中项统一经 `setUiSegmentedValue(bar, value, opts)` 或 `createUiSegmentedBar` 回调更新 `aria-selected` / `aria-checked`、`tabindex` 与 `.is-selected`。

## 3. CSS 与 Token 契约（亮/暗主题 + 桌面/手机双端零溢出）

- **轨道（`.ui-seg-bar`）**：`display: flex; align-items: stretch; gap: var(--ds-space-half); padding: var(--ds-space-half); border-radius: var(--ds-radius-pill); background: var(--ctl-neutral-bg); min-width: 0; box-sizing: border-box;`。紧凑/行内并排场景叠加 `.ui-seg-bar--inline`（`display: inline-flex; width: auto; max-width: 100%;`）与 `.ui-seg-bar--compact`。
- **选项（`.ui-seg-tab`）**：`flex: 1 1 0; min-width: 0; border: 0; background: none; color: var(--ctl-neutral-ink); font-family: var(--ds-font-ui); font-size: var(--ds-fs-btn); font-weight: var(--ds-fw-btn); line-height: var(--ds-lh-tight); padding: var(--ds-space-1h); border-radius: var(--ds-radius-pill); text-align: center; transition: background var(--dur-2) ease, color var(--dur-2) ease;`。
- **零溢出换行纪律（320px/375px 窄视口）**：`.ui-seg-tab` 必须声明 `white-space: normal; overflow-wrap: anywhere;`（禁止 `white-space: nowrap` 撑爆容器或截断词面）。
- **选中态**：`[aria-selected="true"]` / `[aria-checked="true"]` / `.is-selected` / `.active` 统一落 `background: var(--ctl-primary-bg); color: var(--ctl-primary-ink);`（亮/暗主题自适应，单源在 `css/ui-kit.css`）。
- **焦点环与减动效**：`:focus-visible` 使用 `var(--nf-focus-ring-w) solid var(--nf-focus-ring)` 内偏移；`@media (prefers-reduced-motion: reduce)` 将过渡时长收至 `0.01ms`。

## 4. 全站盘点与迁移台账

| 位置 | 所在文件 | 迁移后结构 / 状态 |
|---|---|---|
| 设置页服务商类型切换条（原型基准） | `js/sidebar/providerPanel.js`（`#provider-type-tabs`） | 已接入 `createUiSegmentedBar`（保留 `.nf-ptabs` / `.nf-ptab` 单源别名以满足 `check-provider-panel.mjs` P3） |
| 设置页模型规则三态切换条 | `js/modelPanel.js`（`#model-chain-modes`） | 通过 `createSegmentedRow` / `createSegmentedButton` 共享 `.ui-seg-bar` + `bindUiSegmentedBar` |
| 个人资料与记忆切换条（桌面资料弹窗 + 手机「我」页） | `js/userMemoryEntry.js`（`.spm-tabs`） | 已迁移至 `createUiSegmentedBar` / `setUiSegmentedValue`，删除 `css/botMode.css` 旧 `.spm-tabs` / `.spm-tab` 私造样式 |
| Bot 创建头像方式切换条 | `js/botMode.js`（`.bot-create-avatar-tabs`） | 已迁移至 `createUiSegmentedBar`，删除 `css/botMode.css` 旧 `.bot-create-avatar-tabs` / `.bot-create-avatar-tab` 样式 |
| Token 用量统计范围/维度/色阶/下钻切换条（4 处） | `js/usageDashboard.js`（`.ud-sranges` / `.ud-hdims` / `.ud-colormode` / `.ud-drill-dims`） | 已全部迁移至 `createUiSegmentedBar`，删除 `css/usage.css` 重复样式 |
| 变更队列视图与门禁证据切换条（2 处） | `js/changeQueuePanel.js`（`.cq-tabs` / `.cq-ev-tabs`） | 已迁移至 `.ui-seg-bar` + `.ui-seg-tab` + `bindUiSegmentedBar`，删除 `css/changeQueuePanel.css` 重复样式 |

## 5. 门禁校验边界

`scripts/check-segmented-switch-bar.mjs` 负责强制守卫：
1. `segmented-switch-bar-spec.md`、`css/ui-kit.css`（`.ui-seg-bar`、`.ui-seg-tab`、`--ctl-neutral-bg`、`--ctl-primary-bg`、`overflow-wrap: anywhere`）与 `js/uiKit.js`（`createUiSegmentedBar`、`bindUiSegmentedBar`、`setUiSegmentedValue`）单源完整；
2. 已收编的业务模块（`providerPanel.js`、`userMemoryEntry.js`、`botMode.js`、`usageDashboard.js`、`changeQueuePanel.js`）必须调用标准组件或绑定标准类，禁止回退私造平行样式；
3. `css/botMode.css`、`css/usage.css`、`css/changeQueuePanel.css` 不得回潮定义已退役的 `.spm-tabs` / `.bot-create-avatar-tabs` / `.ud-sranges` / `.ud-hdims` / `.cq-tabs` / `.cq-ev-tabs` 平行轨道样式。
