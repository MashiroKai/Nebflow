---
type: spec
status: active
---

# 并排按钮规范（button row spec）

> 作者令（2026-12-04 晚，逐字）：
> 「并排的按钮按我们提醒事项的风格 并且固化为标准 加 lint 检查」
>
> 权威视觉来源：作者提供的苹果提醒事项（Apple Reminders）截图，以及待办批分支 `feat/todo-apple-realign-20261204`（`.ta-pill` / `.ta-pill-btn` / `.ta-list-tool` / `.ta-tool-btn`）与画布既有同源胶囊（`.canvas-zoom-bar` / `.nf-dv-allgroup`）。
> 本文是**并排按钮面的唯一规范正文**，机器判据执行器 = `scripts/check-button-row.mjs`（台账 = `scripts/button-row-baseline.json`）。

---

## 1. 标准要点十条

1. **适用范围**：两个及以上水平并排的可操作按钮（工具条、面板底栏操作组、批量操作条、卡片操作行、表单底部操作组等）。
2. **胶囊容器形态**：容器采用全圆角胶囊 `border-radius: var(--ds-radius-pill)`（`999px`），`display: inline-flex; align-items: center`，内部钮不换行或仅在极端窄宽下受控换行；容器本身承担玻璃材质与悬浮投影。
3. **玻璃材质单源**：容器直接纳入 `css/glass.css` 唯一玻璃配方声明（`background: var(--nf-glass-bg)`、`-webkit-backdrop-filter / backdrop-filter: var(--nf-glass-input-filter)` 即 `blur(24px) saturate(1.15)`、`border: var(--nf-glass-border)`、`box-shadow: var(--btn-shadow)` 即 `--ds-shadow-float` → `--cv-shadow`，并自动继承 `html.no-backdrop` 降级与 `prefers-reduced-transparency` 档），不另立第二套毛玻璃。
4. **容器内距与最小高度**：
   - **文字钮组（`.ds-btn-row--text`）**：容器内距 `padding: var(--ds-space-1)`（`4px`），钮间等距 `gap: var(--ds-space-1)`（`4px`）；桌面最小总高 `calc(var(--ds-hit-control) + var(--ds-space-1) * 2)`（`40px`），手机（`body.mobile-layer`）最小总高 `var(--band-d)`（`48px`）。
   - **图标钮组（`.ds-btn-row--icon`）**：容器内距 `padding: 0`，钮间等距 `gap: 0`（正方形/正圆热区紧邻排布，中心距已等于钮径），桌面总高 `var(--cv-size-circle, 40px)`（`40px`），手机总高 `var(--band-d, 48px)`（`48px`，对齐 `--mcap-h`）。
5. **钮同尺寸、等距、零描边、零分隔**：同一胶囊内的所有成员钮（`.ds-btn-row__item`）高度一致、间距相等；成员钮**自身不描边**（`border: none`）、**不设分隔线**（禁 `border-left/right` 或竖线伪元素）、默认态**透明底且无阴影**（`background: transparent; box-shadow: none`）。
6. **双形态（图标钮与文字钮）**：
   - **图标钮（`.ds-btn-row__item--icon`）**：等宽正圆（`border-radius: var(--ds-radius-pill)`，`padding: 0`），桌面 `40×40px`（`--cv-size-circle`）、图标 `18px`（`--cv-icon`）；手机 `48×48px`（`--band-d`）、图标 `20px`（`--band-icon`）。
   - **文字钮（`.ds-btn-row__item`）**：胶囊形（`border-radius: var(--ds-radius-pill)`），桌面高 `var(--ds-hit-control)`（`32px`）、水平内距 `0 var(--ds-space-3)`（`12px`）、字号 `var(--ds-fs-btn)`（`12px`）、字重 `var(--ds-fw-btn)`（`500`）、行高 `var(--ds-lh-tight)`（`1`）、`white-space: nowrap`；手机高 `calc(var(--band-d, 48px) - var(--ds-space-2))`（`40px`）、水平内距 `0 var(--ds-space-3)`（`12px`），窄屏（`≤390px`）水平内距收一档为 `0 var(--ds-space-2)`（`8px`），字号与触控热区不变。
7. **交互六态与选中态（全走令牌，浅/深双主题自适应）**：
   - **默认（Rest）**：`background: transparent`，`color: var(--ds-text-bright)`。
   - **悬停（`:hover`，必须关在 `@media (hover: hover)` 内）**：`background: var(--btn-hover-bg)`（无描边）。
   - **按下（`:active`）**：`background: var(--btn-press-bg)` + `transform: scale(var(--btn-press-scale))`（`0.98`，触屏 `@media (hover: none)` 使用 `--btn-press-scale-touch` `0.97`）；`prefers-reduced-motion: reduce` 下撤销缩放改用 `opacity: var(--btn-press-fade)`。
   - **选中/锁存（`.is-selected` / `[aria-pressed="true"]`）**：`background: rgb(var(--sapphire) / 0.14)`，`color: rgb(var(--sapphire))`，`box-shadow: var(--btn-shadow)`（对齐 `.ta-pill-btn.on` 与 `.canvas-pan-toggle.is-on`）。
   - **禁用（`:disabled` / `[aria-disabled="true"]`）**：`opacity: var(--btn-disabled-opacity)`（`0.5`），`cursor: not-allowed`，撤销 `:active` 缩放。
   - **焦点可见（`:focus-visible`）**：`outline: var(--nf-focus-ring-w) solid var(--nf-focus-ring)`，`outline-offset: calc(var(--nf-focus-ring-w) * -1)`（内缩描边环，不裁切于胶囊圆角之外，不用 `box-shadow`）。
8. **主操作表达（Primary Action）**：不得通过加大尺寸或单独加边框区分主次；主操作钮（`.ds-btn-row__item--primary`）通过**实底墨色填充胶囊**表达：`background: var(--btn-primary-bg)`、`color: var(--btn-primary-ink)`、`box-shadow: var(--btn-shadow)`、`border: none`；悬停 `var(--btn-primary-bg-hover)`、按下 `var(--btn-primary-bg-active)`。
9. **桌面与手机两档尺寸**：桌面与手机共享同一套 `.ds-btn-row` / `.ds-btn-row__item` 类名；手机档通过 `body.mobile-layer` 令牌覆盖自动升档到触控热区（文字钮高 `var(--ds-hit-tap, 40px)`，图标钮径 `var(--band-d, 48px)`），无需第二套 HTML 结构或第二套类族。
10. **与 Canvas 圆钮族的关系及何时不该用**：
    - **与 Canvas 圆钮族（`.canvas-button.g2-fab`）互补不冲突**：单颗独立悬浮操作钮（如模型规则面板底栏左角「查看源码」、右角「Ask」）继续使用 `.canvas-button.g2-fab`；两颗及以上并排操作钮必须收编到 `.ds-btn-row` 胶囊内。
    - **何时不该用**：① 单一按钮（直接用 `.ds-btn` / `.g2-fab` / `.ds-turn-btn`）；② 垂直堆叠或全宽列表行操作；③ 纯列表行内单颗图标操作（如删除圆钮）；④ 已有专属分段单选契约的导航切换条（如 `.mp-modes`、`.reminder-repeat-seg` 等可按各自单选语义保留或后续评估）。

---

## 2. 共享组件类名与令牌映射

唯一实现位于：
- 结构与态层：`src/main/resources/web/css/design-system.css`（`.ds-btn-row` 节）
- 玻璃材质单源：`src/main/resources/web/css/glass.css`（并入 `.ta-pill` / `.canvas-zoom-bar` / `.nf-dv-allgroup` 同条玻璃声明及 `html.no-backdrop` 降级）

| 类名 | 角色 | 核心令牌 |
|---|---|---|
| `.ds-btn-row` | 胶囊容器（默认文字钮行） | `border-radius: var(--ds-radius-pill)`、`padding: var(--ds-space-1)`、`gap: var(--ds-space-1)`、`box-shadow: var(--btn-shadow)` |
| `.ds-btn-row--icon` | 图标钮胶囊容器修饰 | `padding: 0`、`gap: 0`、高 `var(--cv-size-circle, 40px)`（手机 `var(--band-d, 48px)`） |
| `.ds-btn-row--text` | 文字钮胶囊容器修饰（显式） | `padding: var(--ds-space-1)`、`gap: var(--ds-space-1)` |
| `.ds-btn-row__item` | 胶囊内成员钮（次级/默认） | `border: none`、`background: transparent`、`border-radius: var(--ds-radius-pill)`、桌面高 `var(--ds-hit-control)` / 手机 `var(--ds-hit-tap, 40px)`、内距 `0 var(--ds-space-3)`、字号 `var(--ds-fs-btn)`、字重 `var(--ds-fw-btn)` |
| `.ds-btn-row__item--icon` | 成员图标钮修饰 | 正圆宽高 `var(--cv-size-circle, 40px)`（手机 `var(--band-d, 48px)`）、`padding: 0`、SVG `var(--cv-icon, 18px)`（手机 `var(--band-icon, 20px)`） |
| `.ds-btn-row__item--primary` | 胶囊内主操作钮 | `background: var(--btn-primary-bg)`、`color: var(--btn-primary-ink)`、`box-shadow: var(--btn-shadow)` |
| `.ds-btn-row__item.is-selected` / `[aria-pressed="true"]` | 选中/锁存态 | `background: rgb(var(--sapphire) / 0.14)`、`color: rgb(var(--sapphire))`、`box-shadow: var(--btn-shadow)` |

---

## 3. 待办批分支（`feat/todo-apple-realign-20261204`）合入对应关系表

待办批分支中的提醒事项形态实现与本规范同源。待办批分支合入主线时，按下表将私有类替换为共享组件类，并移除 `mobile-todo-apple.css` 中重复的胶囊造型规则：

| 待办批当前类名 / 选择器 | 迁移后共享类 | 说明 |
|---|---|---|
| `.ta-pill` | `.ds-btn-row.ds-btn-row--icon.ta-pill` | 保留 `.ta-pill` 作为定位钩子（`position: absolute; top: 0; right: 0`），胶囊圆角/玻璃/投影交由 `.ds-btn-row` |
| `.ta-pill-btn` | `.ds-btn-row__item.ds-btn-row__item--icon.ta-pill-btn` | 48×48px 热区、透明底、零描边、过渡、按压、焦点环交由 `.ds-btn-row__item` |
| `.ta-pill-btn.on` / `[data-on="1"]` | `.ds-btn-row__item.is-selected` | 统一使用 `sapphire 14%` 底 + `sapphire` 字 + `var(--btn-shadow)` |
| `.ta-list-tool` / `.ta-tool` | `.ds-btn-row.ds-btn-row--icon.ta-list-tool` | 键盘上方底部胶囊工具条保留 `fixed` 定位与 `justify-content: space-around`，胶囊外观归 `.ds-btn-row` |
| `.ta-tool-btn` | `.ds-btn-row__item.ds-btn-row__item--icon.ta-tool-btn` | 内部图标钮统一交由 `.ds-btn-row__item--icon` |

---

## 4. 机检判据（`scripts/check-button-row.mjs`）

| 编号 | 判据 | 说明 |
|---|---|---|
| **BR1** | 共享组件单源完整 | `button-row-spec.md`、`design-system.css`（`.ds-btn-row` / `.ds-btn-row__item` 六态与双端尺寸）、`glass.css`（`.ds-btn-row` 纳入玻璃单源与 `no-backdrop`）三处齐备 |
| **BR2** | 胶囊内钮禁常态描边/分隔/字面投影 | `.ds-btn-row__item` 及已收编/对标并排钮族规则中，常态不得声明非零 `border*` / `outline`（`:focus-visible` 除外）或字面量 `box-shadow` |
| **BR3** | 容器圆角/间距/钮尺寸令牌化 | `.ds-btn-row` 的 `border-radius` 必须为 `var(--ds-radius-pill)`，间距与钮高必须走 `--ds-*` / `--band-*` / `--cv-*` 令牌 |
| **BR4** | 并排按钮组收编与基线台账棘轮 | 扫描 `index.html` 与 `web/js/**/*.js` 中包含 2 个及以上并排 `<button>` 的操作容器：未挂 `.ds-btn-row` 者必须在 `scripts/button-row-baseline.json` 登记；**新代码零容忍**，存量只许降不许升 |
| **BR5** | 禁内联样式绕过 | `.ds-btn-row` 内 `<button>` 不得写内联 `style="...border..."` 或 `style="...outline..."` |
