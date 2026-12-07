---
type: spec
status: active
---

# Edge Padding Specification（边缘留白规范）

Author directive (2026-12-07):「边缘留白 要成为我们的设计规范和自动化检查 你的provider离边缘太近了」
Originating settings baseline (2026-12-04):「设置里的这两项做的太丑了，完全没有考虑边缘留白的设计，和我们整理的设计风格不符，同时加上测试和断言来优化这个问题，就是边缘留白」

本文件是 Stand 前端**容器边缘留白（Edge Padding / Safe Margin）**的唯一规范正文；静态闸 `scripts/check-edge-padding.mjs` 直接解析本文件登记表执行检查，运行时几何回归见 `tests/settings-edge-padding.spec.mjs`。

---

## §1 核心原则（零贴边铁律）

1. **禁止内容贴边（Zero 0px Flush）**：任何带边框、底色或卡片边界的容器（设置卡、Provider 卡片、弹窗、手机端抽屉/浮层），其内部文本、徽标、输入框、按钮、列表行均不得出现 `0px` 横向内距或贴着容器边线/分割线渲染。
2. **令牌单源（Token-Only）**：所有边缘留白必须消费 `--ds-space-*`（或由此派生的 `--set-*`、`--mpad-x`、`--ds-modal-*`、`--mchrome-clear`、`--mobile-scroll-end`），禁止硬编码新字面量。
3. **双端同档（Desktop + Mobile）**：
   - 桌面端与手机端共用同一套安全边距等级；
   - 手机端在顶部胶囊区与底部浮动 Dock 区必须额外保留 `--mchrome-clear` 与 `--mobile-scroll-end` 净空。
4. **单层供距（No Double-Padding / No Missing-Padding）**：外层已提供横向安全内距（如 `.set-disclosure-body` 的 `--set-row-pad-x` = `16px`）时，内部嵌合行（如 `.nf-provider-toggle-row`）横向内距归零以对齐同轨；若无外层供距，子容器自身必须补齐规范档位。

---

## §2 各类容器最小边缘留白标准

| 容器层级 | 适用组件 / 选择器 | 桌面端最小横向留白 | 桌面端最小纵向留白 | 手机端最小留白（≤ 768px） | 绑定令牌 |
|---|---|---|---|---|---|
| **L1 面板 / 页面容器** | `#settings-content`、`.mobile-page-body`（由子卡供距时子卡负责） | `>= 16px` | `>= 16px`（底 `>= 24px`） | 横 `>= 16px`；顶 `>= --mchrome-clear + safe-area`；底 `= --mobile-scroll-end` | `--set-panel-pad-x` (`--ds-space-4`), `--set-panel-pad-y` (`--ds-space-4`), `--set-panel-pad-b` (`--ds-space-6`), `--mpad-x`, `--mchrome-clear`, `--mobile-scroll-end` |
| **L2 设置主卡片与行族** | `.set-card` 内部 `.set-row` / `.set-nav` / `.set-disclosure` / `.set-disclosure-body` / `.set-actions` / `.set-sub` | `>= 16px` | `>= 8px`（行 `10px`） | 横 `>= 16px` (`--mpad-x`)；纵 `>= 8px` | `--set-row-pad-x` (`--ds-space-4`), `--set-row-pad-y`, `--mpad-x`, `--ds-space-2` |
| **L3 嵌套子卡 / Provider 卡片** | `.cfg-card` 内部 `.cfg-card-header` / `.cfg-card-meta` / `.cfg-model-row` / `.cfg-empty` | `>= 12px` | `>= 6px`（元信息/模型行 `6px`，头/空态 `8px`）；Flex `gap >= 6px` | 横 `>= 12px`；纵 `>= 6px` | `--ds-space-3` (`12px`), `--ds-space-2` (`8px`), `--ds-space-1h` (`6px`) |
| **L4 弹窗 / 对话框内容区** | 整卡类：`#modal-box` / `#delete-box` / `#conflict-box` / `#memory-modal`；分段类：`.cfg-modal-title` / `.cfg-modal-body` / `.cfg-modal-actions` / `.mp-body` / `.search-controls` | 分段类 `>= 16px`；整卡类 `>= 20px`（基础弹窗 `24px`） | `>= 10px`（正文/动作 `12px–24px`） | 全屏铺平弹窗保持内容区横 `>= 16px`；顶 `>= --mchrome-clear + safe-area` | `--ds-space-4`, `--ds-space-5`, `--ds-space-6`, `--ds-modal-head-pad`, `--ds-modal-body-pad`, `--mchrome-clear` |
| **L5 手机端抽屉 / 悬浮卡片** | `.bgagent-sheet-card`、`.mobile-page-body`、`.mobile-page` 滚域 | — | — | 视口边距 `>= 16px`；卡片内距 `>= 12px`；滚域底净空 `= --mobile-scroll-end` | `--ds-space-3`, `--ds-space-4`, `--mobile-scroll-end` |

---

## §3 机检登记表（`scripts/check-edge-padding.mjs` 单源）

每行格式：`selector | cssFile | minPadX | minPadY | allowedTokens`

<!-- edge-padding-registry:begin -->
| selector | cssFile | minPadX | minPadY | allowedTokens |
|---|---|---|---|---|
| `#settings-content` | `css/settingsRows.css` | 16 | 16 | `--set-panel-pad-x,--set-panel-pad-y,--set-panel-pad-b,--ds-space-4` |
| `.set-nav, .set-row` | `css/settingsRows.css` | 16 | 10 | `--set-row-pad-x,--set-row-pad-y,--mpad-x` |
| `.set-disclosure` | `css/settingsRows.css` | 16 | 10 | `--set-row-pad-x,--set-row-pad-y,--mpad-x` |
| `.set-disclosure-body` | `css/settingsRows.css` | 16 | 0 | `--set-row-pad-x,--ds-space-2` |
| `.set-actions` | `css/settingsRows.css` | 16 | 8 | `--set-row-pad-x,--ds-space-2` |
| `.cfg-card-header` | `css/sidebar.css` | 12 | 8 | `--ds-space-3,--ds-space-2` |
| `.cfg-card-meta` | `css/sidebar.css` | 12 | 6 | `--ds-space-3,--ds-space-1h` |
| `.cfg-model-row` | `css/sidebar.css` | 12 | 6 | `--ds-space-3,--ds-space-1h` |
| `.cfg-empty` | `css/sidebar.css` | 12 | 8 | `--ds-space-3,--ds-space-2` |
| `.cfg-modal-title` | `css/sidebar.css` | 16 | 10 | `--ds-space-4,--ds-space-block-y` |
| `.cfg-modal-body` | `css/sidebar.css` | 16 | 12 | `--ds-space-4,--ds-space-3` |
| `.cfg-modal-actions` | `css/sidebar.css` | 16 | 10 | `--ds-space-4,--ds-space-block-y` |
| `#modal-box` | `css/modal.css` | 24 | 24 | `--ds-space-6` |
| `.mp-body` | `css/modal.css` | 16 | 12 | `--ds-space-4,--ds-space-3` |
| `body.mobile-layer .bgagent-overlay .bgagent-sheet-card` | `css/mobileLayer.css` | 12 | 12 | `--ds-space-3` |
<!-- edge-padding-registry:end -->

---

## §4 禁用旧类与反模式

1. **禁止发射已退役设置行壳**：JS/HTML 不得再发射 `class="settings-row"` 或 `class="settings-label"`（包括 `#provider-type-extra` 开关行），必须使用 `.set-row` 或专用 `.nf-provider-toggle-row`。
2. **禁止裸 `0px` 横向留白**：`.cfg-card-meta`、`.cfg-empty` 等子卡片内容槽不得省略规则或写 `padding: * 0`。
3. **禁止负边距越界**：子块不得通过负 `margin-inline` 抵消外层安全区。

相关：[[design-tokens-ledger]]、[[panel-spec]]、[[mobile-chrome-spec]]。
