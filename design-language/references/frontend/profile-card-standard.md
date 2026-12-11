---
type: design-spec
status: active
---

# 资料卡统一设计标准（Profile Card Standard）

本标准以已验收的 Bot 资料页（`05898075c898422b8b4baa06d7682474d3a10aa7`）为蓝本，统一 Stand 全站**实体资料卡与创建卡**的视觉结构、交互分层、响应式对齐与自动化校验口径。

---

## 1. 适用范围与全量登记表

所有实体资料卡与创建卡必须使用本标准定义的共享组件与布局骨架（`js/components/profileCardKit.js` + `css/settingsRows.css`），不得各自另起散落表单或旧式弹窗。

| 卡片 ID | 所属模块 | 入口函数 | 形态 | 校验级别 |
|---|---|---|---|---|
| `bot-profile` | `src/main/resources/web/js/botMode.js` | `openBotProfileModal` | 资料/编辑 | 强门禁 |
| `bot-create` | `src/main/resources/web/js/botMode.js` | `openBotFormModal` / `openCreateBotModal` | 创建 | 强门禁 |
| `friend-profile` | `src/main/resources/web/js/profileFace.js` | `openFriendProfile` | 资料/编辑 | 强门禁 |
| `group-profile` | `src/main/resources/web/js/profileFace.js` | `openGroupProfile` | 资料/管理 | 强门禁 |
| `group-create` | `src/main/resources/web/js/friendGroups.js` | `openCreateGroupDialog` | 创建（成员多选） | 登记在册 |
| `user-profile` | `src/main/resources/web/js/settingsIdentity.js` + `js/mobile/meFace.js` | `openProfileFace` / `buildMeFace` | 个人身份页 | 登记在册（`check-panel-uniform`） |
| `project-create` | `src/main/resources/web/js/projectTab.js` | `openProjectCreateModal` | 创建（工作区） | 登记在册 |

> 新增同类资料卡或创建卡时，必须先在本登记表登记并通过 `scripts/check-profile-card-standard.mjs` 校验，禁止绕开登记直接新增独立资料表单。

---

## 2. 结构与视觉规范

### 2.1 顶部头像区（`.profile-hero`）
1. **居中纵排**：72px 圆形/圆角头像（`.profile-hero-avatar-wrap`）+ 名称行（`.profile-hero-name-row`）+ 精简元信息副标题（`.profile-hero-sub`）。
2. **禁止头像小绿点**：不得在资料卡头像上挂载 `.profile-hero-dot` 等在线状态小绿点。
3. **身份胶囊**：名称右侧可附精简 `.profile-hero-pill`（如 `默认 Bot` / `Bot` / `新建 Bot` / `好友` / `群聊`）。
4. **快捷操作区**：需要头像操作或主快捷动作时，使用 `.profile-hero-actions` + `.profile-hero-action-btn`（如 `发消息`、`更换头像`、`编辑像素头像`）。

### 2.2 分组卡片（`.profile-sec` > `.set-card.profile-set-card` > `.set-group`）
1. **极简无标题**：禁止卡外顶部标题（`.profile-sec-label` / `.set-sec-title`）、禁止冗余 `(i)` 说明气泡（`.info-tip` / `infoTip`）、禁止底部/行间大段解释性文字（`.pf-note` / `.bot-field-hint`）。
2. **行内细分隔线**：同一 `.set-group` 内的相邻 `.set-row` / `.set-nav` 自动通过 CSS 伪元素绘制行内细分隔线，无需手动插入 `<hr>`。
3. **左图标 + 单行标题 + 右侧控件同排对齐（桌面端与 390px 手机端一致）**：
   - **设置行（`.set-row.sp-panel-row.profile-card-row`）**：左侧为 16px 图标（`.set-nav-ic`）+ 单行标题（`.set-row-label`，单行截断不换行）；右侧控件容器（`.set-row-ctrl`）靠右对齐（`justify-content: flex-end`），在桌面端与 390px 手机端均保持左右同排不折行、不横向溢出：
     - Toggle 开关（`createToggle`）：靠右对齐；
     - 胶囊选择器（`createStandSelect`）：靠右对齐；
     - 内联输入（`.profile-inline-input`）：右对齐（`text-align: right`），静态无框、悬停/聚焦显框；
     - 只读值（`.profile-value-mono`）：右对齐单行截断。
   - **导航行（`button.set-nav.profile-card-nav`）**：左侧为 16px 图标 + 单行标题（`.set-nav-label`）；右侧为摘要值（`.set-nav-val`）+ 右箭头（`.set-nav-chev`）。

### 2.3 子内页（Subpage）
1. **长文本与二级配置进子内页**：人设/介绍、Soul.md、群公告/简介、我的群备注、成员管理/邀请、飞书绑定等长文本或二级配置一律收敛到子内页，主面只保留 `.set-nav` 摘要入口。
2. **桌面端**：在 `.profile-modal-frame` 内嵌切换子内页，顶栏使用玻璃返回按钮（`<`，`chevron-left`，`ui-close-btn`）+ 标题。
3. **手机端**：使用共享 `buildPanelPageHeader({ label, onBack })` 渲染左上返回按钮 + 居中标题胶囊（`.mobile-panel-capsule`）。

### 2.4 底部危险操作区（`.profile-danger-card`）
- 删除好友、拉黑好友、退出群聊、解散群聊、删除 Bot 等破坏性操作统一收敛为底部独立全宽 `.set-card.profile-set-card.profile-danger-card`，内部按钮使用 `.profile-danger-btn`（红色文字、全宽居中、44px 最小触控高度）。

### 2.5 顶栏与主操作控制
- **桌面端**：使用 `.ui-panel-fab-bar` + `createUiPillGroup` 承载关闭与保存/创建等胶囊按钮组。
- **手机端**：使用 `buildPanelPageHeader` 承接返回，右上角通过 `mountCornerFabs` 挂载主操作按钮（主保存/创建按钮必须带 `.ui-pill-btn-primary`）。

---

## 3. 禁令清单（自动化门禁红线）

1. **禁止回退旧式表单**：强门禁资料卡内禁止使用 `.bot-field`、`.bot-field-label`、`.bot-btn-primary`、`.bot-btn-secondary`、`.pf-danger-section`、`.pf-edit-bar`、`.g2-fab`。
2. **禁止头像绿点与冗余说明**：禁止在资料卡头像区渲染 `.profile-hero-dot`；禁止使用 `.profile-sec-label`、`.pf-note` 及 `(i)` 信息气泡。
3. **禁止 Bot 卡出现已精简字段**：Bot 资料卡与 Bot 创建卡均不得包含主模型（`modelRef`）、思考模式（`thinkingMode`）或权限默认（`safetyMode`）选项，只保留显示名称、人设/介绍、后台智能体默认模型（`subagentModelRef`）、归属项目、Bot 型插件等标准项。

---

相关：[[panel-spec]]、[[ui-kit-spec]]、[[action-pill-group-spec]]、[[selector-standard-spec]]、[[disclosure-dedup-spec]]。
