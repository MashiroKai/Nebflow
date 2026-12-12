---
type: spec
status: active
---

# 移动端 UI chrome —— dock 悬浮与页面内悬浮条（mobile chrome spec）

> 作者裁定（2026-11-21 10:41 console，逐字）：
> 「手机端 dock 在其他页面都是悬浮效果，但主会话却是截断的——落成标准和规范，
> 进行自动化检查，都得是悬浮的」。
>
> 本文是**「移动端底部 dock（全局导航条）长什么样、以什么形态贴在屏幕上」的唯一规范
> 正文**：悬浮要求、禁形清单、与页面内悬浮操作条的分层与间距、垫层登记表。
> 可执行面 = `scripts/check-mobile-dock-float.mjs`（前端门禁链 `make frontend-gates` +
> CI + 单闸 `make mobile-dock-float`）；本文件 §1.3 / §3 两张表**是它的数据面**，
> 脚本逐行读。**改判据改本文，改登记也改本文**，脚本只是执行器。

## 0. 两个层次：dock ≠ 页面内悬浮条

作者说的「悬浮」在手机层里落在**两个不同层次**上，混为一层就会互相越界：

| 层 | 是什么 | 座位 | 出现面 | 例 |
|---|---|---|---|---|
| **L1 dock** | 全局导航条（五栏胶囊） | 视口底缘之上，浮在**所有**页面内容之上（`z 200`） | 恒在、跨页恒定 | `#mobile-dock` |
| **L2 页面内悬浮条** | 某页自己的浮件带（底右浮钮组 / 输入条 / 工具条） | 浮在 dock **之上**，与 dock 留呼吸缝 | 按页出现 | `.ta-fab-wrap` / `.fm-input-bar` / `#input-area` / `.proj-create-fab` / `[data-plugins-add]` |

两条铁律把两层隔开：**L1 恒悬浮、跨页零差**；**L2 的座位必须由 L1 派生**
（`--mobile-dock-clearance` = dock 高 + 呼吸缝 + 底内距 + 安全区），**禁贴视口底
（`bottom: 0`）**——贴底的浮条会落进 dock 带、被胶囊压住。

## 1. dock 悬浮（作者裁定 2026-11-21 10:41 的判据正文）

**判定一句话：dock 在**任何**手机层页面上都是同一枚悬浮胶囊 —— 内容从它背后穿过，
玻璃糊到真实内容；不存在「贴底直角」「被垫层截断」这类第二种形态。**

### 1.1 要求条目

| 号 | 要求 | 机械口径（闸读得到的那一半） |
|---|---|---|
| D-1 全页悬浮 | 所有页面（**含聊天根 / 消息页**）dock 形态逐值相同：胶囊圆角、左右底三边离屏边、浮于内容之上 | `#mobile-dock` 单源规则声明 `position: fixed` + `left/right: var(--dock-inset-x)` + `bottom: calc(env(safe-area-inset-bottom,0px) + var(--dock-inset-b))` + `height: var(--dock-h)` + `border-radius: var(--ds-radius-pill)` |
| D-2 禁截断变体 | 禁贴底直角（`bottom: 0` + 直角）、禁通栏满宽（`left/right: 0`）、禁任何页面把 dock 改藏 / 改形 | 同在 `#mobile-dock` 规则上禁 `bottom: 0` / `border-radius: 0` / `left: 0` / `right: 0` / `width: 100%` / `height: 100%` |
| D-3 单源 | dock 的几何只有一处正文（`css/mobileLayer.css`）；别处只许提供**材质**（毛玻璃名单） | `#mobile-dock` 的几何声明出现在任何**其它** CSS 文件 = 红；`css/glass.css` 只许 `backdrop-filter` / `background` 两类声明 |
| D-4 带区无垫层 | dock 身后到底缘那条带区**不得有任何不透明垫底层**——垫层会把「内容穿过玻璃」变成「内容被硬切」 | `#mobile-pages` 容器（含 `::before` / `::after`）零背景（`transparent` / `none` / 缺省）；容器是零交互壳，它一上色就盖住宿主聊天根 |
| D-5 页面全高 | 页面壳 `top: 0; bottom: 0` 铺满视口；禁把页面底缘收到 dock 上缘（收短 = dock 读起来在「页面外」，内容不再穿过玻璃） | `.mobile-page` 的几何规则必须 `top: 0` 且 `bottom: 0`，禁 `bottom: var(--mobile-dock-*)` 之类收短 |
| D-6 呼吸缝 | L2 与 dock 之间留 `--dock-gap`；输入卡底缘 = `--mobile-dock-clearance`（= dock 上缘 + 呼吸缝） | L2 浮条登记表（§1.3）逐行核：座位令牌必须是 `--mobile-dock-clearance` 派生，不是 `bottom: 0` |

### 1.2 本次报障的实锤根因（留档：为什么这条要求需要一道闸）

改前（`mobileLayer.css:867-877`）：`body.mobile-layer #mobile-pages::before` 是一条
`position:absolute; bottom:0; height: var(--mobile-dock-top); background: var(--color-bg)`
的**扁平不透明带**。它 z-index 压到页面 section 之下，本意是「收编根页的带区不
透出下层聊天根」。

- **有 `.live` 页时**：页面是全视口不透明面，天然盖住这条带 ⇒ 零影响（所以
  「其他页面都是悬浮效果」）；
- **聊天根（无 `.live` 页）时**：这条带就是 `#mobile-pages`（z 156）里唯一上色的东西，
  而 `#mobile-pages` 整层压在 `#chat` 之上 ⇒ 滚进该带区（375×812 视口 y750–812）的
  聊天气泡被**硬切遮住**，dock 的毛玻璃采样到的是平坦常量色 = 读起来「半透明实底
  覆盖 / 截断」（作者所见「主会话却是截断的」）。

像素证据（375×812 / 390×844 双档、亮暗双主题）：同一滚动位带区开/关，y799–843
逐行差 86–284 px；把该带底色改红，dock 带立刻跟着变红 ⇒ 它就是挡住内容的那个面。
**修法 = 删掉这条带**（页面全高不透明面本来就承底；聊天根因此真正透过），并把
「容器零背景」钉成闸的 D-4。

### 1.3 L2 浮条座位登记表（本表被 `scripts/check-mobile-dock-float.mjs` 逐行解析，禁改格式）

登记语义：`座位` 列必须是 `--mobile-dock-clearance`（或它的派生式）；写 `bottom: 0`
的浮条 = 落进 dock 带 = 红。加新浮条 = 先改本表再写 CSS。

| 浮条 | 选择器 | 归属页 | 座位（令牌） |
|---|---|---|---|
| 会话输入卡 | `.fm-input-bar` / `#input-area` | 会话页 / 聊天根 | `--mobile-dock-clearance` |
| 待办底右浮钮组 | `.ta-fab-wrap` | 待办根页 | `--mobile-dock-clearance` + `--ds-space-2` |
| 待办详情工具条 | `.ta-tool` | 待办详情页 | `--mobile-dock-clearance`（经 `--ta-band-bottom`） |
| 项目新建钮 | `.proj-create-fab` | 项目/看板页 | `--mobile-dock-clearance` |
| 插件加号 | `[data-plugins-add]` | 插件页 | `--mobile-dock-clearance` |
| 定时任务钮 | `.reminder-fab-add` | 定时任务页 | `--mobile-dock-clearance` |
| Ask 气泡钮 | `.ask-fab` | 看板页 | `--mobile-dock-clearance` |

### 1.4 垫层豁免登记表（本表被 `scripts/check-mobile-dock-float.mjs` 逐行解析，禁改格式）

登记语义：`body.mobile-layer` 下、**底锚（`bottom: 0`）+ 不透明底 + 不在 `.mobile-page`
之内**的规则，逐条具名登记（选择器 + 理由）。**表里空理由 = 红，缺表 = 红；登记的
选择器在 CSS 里不存在 = 陈旧登记 = 红**。`#mobile-pages` 容器本身**不可登记**——
容器零背景是 D-4 的硬判据，不是豁免位。

| 选择器 | 理由 |
|---|---|
| `.mobile-page` | 页面壳本体：全视口不透明面，dock 在它之上悬浮（D-5 的另一半） |
| `.mf-stack-view` | 看板页叠卡视口（页面体内自持面，非 dock 带区垫层；不撑到视口底缘） |
| `.mf-stack-view::before` | 叠卡视口遮罩垫（页内，收在视口边界内） |
| `.mf-deck-thumb .thumb-grid` | 叠卡缩略图的网格图案底（小卡内，非带区） |
| `.mf-deck-thumb .thumb-img` | 叠卡缩略图底色（小卡内，非带区） |
| `.mf-deck-snap` | 叠卡吸附面（小卡内，非带区） |
| `.fm-context-menu` | 长按/右键上下文菜单的**全屏动作表**（B 族，z 320）：那是模态接管整屏、有自己出口，不是「dock 身后的垫层」——它盖住 dock 是模态语义，不是截断 |

## 2. 机检

```
node scripts/check-mobile-dock-float.mjs              # 门禁（红/绿）
node scripts/check-mobile-dock-float.mjs --json       # 机器读
node scripts/check-mobile-dock-float.mjs --inventory  # 盘点（底锚不透明面 + dock 相关规则）
node scripts/check-mobile-dock-float.mjs --root=<dir> # 跑在另一棵检出上（改前/改后对照）
make mobile-dock-float                               # 单闸入口（= FRONTEND_GATES 成员）
```

- **F1**（D-1/D-2）：`#mobile-dock` 单源规则的五条几何判据逐条在场，且禁形清单零命中。
- **F2**（D-3）：`#mobile-dock` 的几何声明只许在 `mobileLayer.css`；`glass.css` 同类
  规则只许材质声明（别的文件出现几何 = 第二套在长）。
- **F3**（D-4）：`#mobile-pages` 容器（含伪元素）零背景 = 硬判据；另加「底锚不透明面
  必须登记」（§1.4）。
- **F4**（D-5）：`.mobile-page` 几何规则 `top:0` + `bottom:0`，禁收短到 dock 上缘。
- **F5**（D-6）：§1.3 登记表逐行的座位令牌必须在 CSS 里真实被该浮条消费。
- 改前/改后同一份脚本（`--root`）：**改前 = 2 红**（F3 容器上色 + F4 缺失/越界按实读），
  **改后 = 0 红**；真渲染读数 = `tests/mobile-dock.spec.mjs`（D13 胶囊几何 / D18 悬浮
  chrome 带）+ `tests/mobile-dock-capsule-shots.mjs`（带区无垫底、玻璃采样真实内容）。

---

## 3. 手机端顶部悬浮件统一规范（mobile top chrome）

> 作者令（2026-12-02 20:54 控制台，逐字）：
> 「然后还有手机端的顶部截断和面板统一设计，这个也没交付给我，就是以手机端个人主页为基准设计的那个任务。主要就是改手机端的顶部按钮的悬浮统一，固定为手机端各面板统一的设计语言。同时加规范和检查防偏离。」
>
> 基准样张 = 手机端「个人主页（`me`）」（左 48×48 圆形毛玻璃返回钮 `.mobile-back-btn.g2-fab` ＋ 居中毛玻璃标题胶囊 `.mobile-panel-capsule.nf-glass` ＋ 右 48×48 动作槽 `.mobile-panel-actions`，承于零高通透带 `.mobile-page-header.ds-chrome-band`）。
> 可执行面 = `scripts/check-mobile-top-chrome.mjs`（单源登记闸）＋ `tests/mobile-top-chrome.spec.mjs`（三档视口 × 深浅色运行时几何闸）。下文 **§3.2 登记表是登记闸的唯一数据面**，脚本逐行解析；新增任何手机顶部悬浮面板/弹层必须先登记本表再写代码，**未登记即红**。

### 3.1 要求条目（T-1 .. T-6）

| 号 | 要求 | 机械口径（静态闸 + 运行时几何闸） |
|---|---|---|
| T-1 零高通透带 | 所有带顶部悬浮件的手机页面/弹层/查看器，顶栏容器必须为零高通透带（`.ds-chrome-band`：`height: 0; pointer-events: none`），禁实底横条头 | 禁 `position: relative` 实底顶栏（如旧 `settings` 72px 底条、旧 `group-create` `.fm-pick-header` 实底条）；正文通过 `padding-top` 让位 |
| T-2 共享圆钮族 | 顶部返回、关闭、右上单动作圆钮统一走 `.g2-fab`（搭配 `.mobile-back-btn` / `.mfs-back` / 统一顶栏动作类）；禁私有尺寸或带阴影圆钮 | `body.mobile-layer` 下：`width: 48px`（`var(--band-d)`）、`height: 48px`、`border-radius: 50%`、`box-shadow: none`、`backdrop-filter !== none`、`top: 16px`（+ safe-area）、左/右距 `16px`、图标 `20px` 居中 |
| T-3 共享标题胶囊 | 居中悬浮胶囊走 `.mobile-panel-capsule.nf-glass`（或聊天/会话身份头共享胶囊外框）；禁纯文字裸标题与省略号截断 | `min-height: 48px`、`border-radius: var(--ds-radius-pill)`、`top: 16px`（+ safe-area）、`max-width: calc(100% - 160px)`、`overflow-wrap: anywhere`；运行时 `textOverflow !== 'ellipsis'`（或长名换行 `sh <= ch + 1`、`sw <= cw + 1`）、不与左右圆钮重叠 |
| T-4 右上动作槽 | 右上动作区锚定 `top: calc(var(--mchrome-top, 16px) + env(safe-area-inset-top, 0px)); right: var(--mchrome-top, 16px)`；单圆钮走 `.g2-fab`，多动作胶囊（如待办 `.ta-pill.nf-glass`）高 `48px`、圆角 `--ds-radius-pill` | 运行时右距 `16px`、顶距 `16px`、高度 `48px` |
| T-5 小屏不裁与桌面零改动 | 360×780 / 390×844 / 430×932 × 深/浅色均不得越界、裁切或压安全区；桌面端（`body:not(.mobile-layer)`）零改动 | 运行时 `left >= 0`、`right <= vw`、`top >= 0`；桌面端按钮/弹窗保持原形态 |
| T-6 通知胶囊对齐 | `#top-overlays > #notification-banner` 对齐胶囊圆角与毛玻璃材质，位于顶栏/头像下方不遮挡 | `.notif-item` 使用胶囊圆角（`--ds-radius-pill`）与 `.nf-glass` 材质令牌 |

### 3.2 手机顶部悬浮件全量登记表（本表被 `scripts/check-mobile-top-chrome.mjs` 逐行解析，禁改格式）

列定义：`编号 | 面板/浮层 | 现属族 | 构造/模块锚点 | 处置与规范口径`

| 编号 | 面板/浮层 | 现属族 | 构造/模块锚点 | 处置与规范口径 |
|---:|---|---|---|---|
| 1 | 个人主页 (`me`) | `panelHeader` 基准族 | `js/mobile/navController.js` (`me`) | 基准不改：`.mobile-page-header.ds-chrome-band` + `.mobile-back-btn.g2-fab` + `.mobile-panel-capsule.nf-glass` |
| 2 | 工作台·项目 (`projects`) | `panelHeader` 共享族 | `js/mobile/navController.js` (`projects`) | 共享族基准一致，纳入全量登记与三档视口几何闸 |
| 3 | 工作台·插件 (`plugins`) | `panelHeader` 共享族 | `js/mobile/navController.js` (`plugins`) | 共享族基准一致，纳入全量登记与三档视口几何闸 |
| 4 | 工作台·用量 (`usage`) | `panelHeader` 共享族 | `js/mobile/navController.js` (`usage`) | 共享族基准一致，纳入全量登记与三档视口几何闸 |
| 5 | 工作台·定时任务 (`reminder`) | `panelHeader` 共享族 | `js/mobile/navController.js` (`reminder`) | 共享族基准一致，纳入全量登记与三档视口几何闸 |
| 6 | 工作台·心跳 (`daemon`) | `panelHeader` 共享族 | `js/mobile/navController.js` (`daemon`) | 共享族基准一致，纳入全量登记与三档视口几何闸 |
| 7 | 工作台·后台任务 (`background`) | `panelHeader` 共享族 | `js/mobile/navController.js` (`background`) | 共享族基准一致，纳入全量登记与三档视口几何闸 |
| 8 | 设置首页 (`settings`) | `panelHeader` 共享族 | `js/mobile/navController.js` (`settings`) | 去除实底条覆写，统一为零高悬浮带 + 正文 `padding-top` 让位 |
| 9 | 设置·STT 高级 (`settings-stt`) | `panelHeader` 共享族 | `js/mobile/navController.js` / `settingsSub.js` (`settings-stt`) | 共享族基准一致，纳入全量登记与三档视口几何闸 |
| 10 | 设置·旧工具结果清理 (`settings-ttl`) | `panelHeader` 共享族 | `js/mobile/navController.js` / `settingsSub.js` (`settings-ttl`) | 共享族基准一致，纳入全量登记与三档视口几何闸 |
| 10a | 设置·消息展示 (`settings-message-display`) | `panelHeader` 共享族 | `js/mobile/navController.js` / `settingsSub.js` (`settings-message-display`) | 共享族基准一致，纳入全量登记与三档视口几何闸 |
| 11 | 收藏页 (`favorites`) | `panelHeader` 共享族 | `js/canvasFavoritesPage.js` | 走 `buildPanelPageHeader` 共享工厂（右动作槽挂 `.cfp-search-btn.g2-fab` 搜索钮），焦点环仅 `:focus-visible` 触发；搜索展开体 = **页体第二行**悬浮胶囊（`.cfp-search-row` / `.nf-glass` pill，不压顶栏，生长锚点 = 右上搜索钮），见 `css/canvasFavorites.css` 顶部块 |
| 12 | 搜索页 (`search`) | `panelHeader` 共享族 | `js/mobile/navController.js` (`search`) | 补齐居中标题胶囊「搜索」，删正文重复大字标题（若有） |
| 13 | 智能体资料页 (`profile`) | `panelHeader` 共享族 | `js/mobile/navController.js` (`profile`) | 补齐居中标题胶囊「智能体资料」 |
| 14 | 社交·好友会话 (`conversation-friend`) | `panelHeader` + `sessionHead` 身份头族 | `js/mobile/sessionHead.js` (`conversation`) | 左 `.mobile-back-btn.g2-fab` + 悬浮身份头 `.mh-idhead`（名字胶囊禁 `ellipsis`）+ `.mh-sess-more.g2-fab` |
| 15 | 社交·群聊会话 (`conversation-group`) | `panelHeader` + `sessionHead` 身份头族 | `js/mobile/sessionHead.js` (`conversation`) | 同好友会话：长群名换行完整显示禁 `ellipsis`，`.mh-sess-more.g2-fab` 挂群资料/群设置 |
| 16 | 社交·设备会话 (`conversation-device`) | `panelHeader` + `sessionHead` 身份头族 | `js/mobile/sessionHead.js` (`conversation`) | 同好友会话：`.mh-idhead` + `.mh-sess-more.g2-fab` 挂设备描述入口 |
| 17 | 聊天根 (`chat`) | `chatChrome` 身份头族 | `js/mobile/chatChrome.js` | `#mobile-fab-layer.ds-chrome-band` + `.mh-chrome-btn.g2-fab` + `.mh-idhead` 共享胶囊外框 |
| 18 | Dock 根页 (`messages`/`contacts`/`workbench`) | 无顶部悬浮件（仅流内搜索/Logo） | `js/mobile/navController.js` | 登记免检：无顶部悬浮返回/胶囊按钮 |
| 19 | 待办首页 (`tasks`) | `panelHeader` 左钮 + `todoV2Panel` | `js/mobile/todoAppleFace.js` / `js/todoV2Panel.js` | 左钮走 `panelHeader`（`.mobile-back-btn.g2-fab`），页体挂载 todoAppleFace 的 `.ta-*` 面（底部浮钮 `.ta-fab-wrap`） |
| 20 | 待办列表 (`todo-apple-list`) | `panelHeader` 左钮 | `js/mobile/todoAppleFace.js` | 左钮走 `panelHeader` 共享族 |
| 21 | 待办详情 (`todo-apple-item`) | `panelHeader` 左钮 + `todoApple` 动作槽 | `js/mobile/todoAppleFace.js` | 左钮走 `panelHeader`，右上 `.ta-pill.nf-glass` + `.ta-save.g2-fab` 对齐共享令牌 |
| 22 | 待办快速决策 (`todo-quick-decision`) | `panelHeader` 左钮 + `todoV2Panel` | `js/mobile/todoAppleFace.js` / `js/todoV2Panel.js` | 左钮走 `panelHeader`（`.mobile-back-btn.g2-fab`），页体挂载 `.v2-shell` |
| 23 | 待办列表右上菜单 (`todoFace`) | 共享圆钮 `.g2-fab` | `js/todoFace.js` | `.tfl-topmenu-btn.g2-fab` 统一消费 `--band-d` (48px) 与 `--mchrome-top` (16px) |
| 24 | Canvas 查看器顶栏 (`canvas` / `canvas-doc`) | `canvasStrip` + `.g2-fab` | `js/mobile/navController.js` | `.mf-cv-toolbar.ds-chrome-band` 左右 `.g2-fab` 去多余阴影/圆角差异；`.mf-strip-chip.on` 标题禁 `ellipsis` 与截断 |
| 25 | Canvas 叠卡视图 (`canvas-stack`) | `panelHeader` / `canvasStack` 共享族 | `js/mobile/navController.js` | `.mf-stack-head` 对齐共享零高悬浮带 + 标题胶囊 + `.mf-stack-x.g2-fab` (48px / 20px 图标) |
| 26 | 图片大图 (`lightbox`) | `panelHeader` / `.g2-fab` 共享族 | `js/lightbox.js` | 关闭/返回钮与收藏/新标签钮全部改为 `48×48` `.g2-fab` 共享悬浮钮，去 30px 暗底私有样式 |
| 27 | 后台智能体浮层 (`bgagent-popup`) | `popSheet` + 共享胶囊族 | `js/bgAgentMobileChrome.js` / `js/bgAgentPopup.js` | `.mfs-back.g2-fab` + `.bgagent-more.g2-fab` + 中间标题改用共享 `.mobile-panel-capsule.nf-glass`（换行禁 `ellipsis`） |
| 28 | Flow 智能体浮层 (`flow-agent-popup`) | `popSheet` + 共享胶囊族 | `js/flowAgentPopup.js` | 经 `mobileSheetBack` 注入 `.mfs-back.g2-fab` + 共享标题胶囊，隐藏 `.flow-agent-header` |
| 29 | 后台任务输出浮层 (`bg-task-output`) | `popSheet` + 共享胶囊族 | `js/bgTaskOutputPopup.js` | 经 `mobileSheetBack` 注入 `.mfs-back.g2-fab` + 共享标题胶囊，隐藏 `.bgt-title-wrap` 与 `.bgt-close` |
| 30 | 心跳配置浮层 (`daemon-config`) | `popSheet` + 共享胶囊族 | `js/daemonPanel.js` | 经 `mobileSheetBack` 注入 `.mfs-back.g2-fab` + 共享标题胶囊，隐藏 `.daemon-config-header` |
| 31 | 模型配置浮层 (`model-panel`) | `popSheet` + 共享胶囊族 | `js/modelPanel.js` | 经 `mobileSheetBack` 注入 `.mfs-back.g2-fab` + 共享标题胶囊，隐藏 `.mp-title` 与 `.mp-close` |
| 32 | 密钥管理浮层 (`secrets-panel`) | `popSheet` + 共享胶囊族 | `js/secretsPanel.js` | 经 `mobileSheetBack` 注入 `.mfs-back.g2-fab` + 共享标题胶囊，隐藏 `.secrets-modal-header` |
| 33 | 服务商配置浮层 (`provider-modal`) | `popSheet` + 共享胶囊族 | `js/sidebar/providersUi.js` | 经 `mobileSheetBack` 注入 `.mfs-back.g2-fab` + 共享标题胶囊，隐藏 `.cfg-modal-title` |
| 34 | 目录规则浮层 (`rules-overlay`) | `popSheet` + 共享胶囊族 | `js/sidebar/pathRules.js` | 经 `mobileSheetBack` 注入 `.mfs-back.g2-fab` + 共享标题胶囊，隐藏 `#rules-modal-title` |
| 35 | 工作区目录选择器 (`workspace-picker`) | `popSheet` + 共享胶囊族 | `js/workspacePicker.js` | 经 `mobileSheetBack` 注入 `.mfs-back.g2-fab` + 共享标题胶囊，隐藏 `.wsp-title` |
| 36 | 新建项目浮层 (`projects-create`) | `popSheet` + 共享胶囊族 | `js/projectTab.js` | 经 `mobileSheetBack` 注入 `.mfs-back.g2-fab` + 共享标题胶囊，隐藏 `.wsp-title` |
| 37 | 资料编辑浮层 (`settings-profile`) | `popSheet` + 共享胶囊族 | `js/settingsIdentity.js` | `.mfs-back.g2-fab` + 顶部共享标题胶囊，去正文冗余大标题 |
| 38 | 好友/群资料弹窗 (`profile-modal`) | `popSheet` + 共享胶囊族 | `js/profileFace.js` | `.mfs-back.g2-fab` + 顶部共享标题胶囊，去正文冗余 `.cfg-modal-title` 大标题 |
| 39 | 设备传输/描述浮层 (`dropbox-modal`) | `popSheet` + 共享胶囊族 | `js/dropbox.js` | `.mfs-back.g2-fab` + 顶部共享标题胶囊（手机层不建 `.dropbox-close` 叉号） |
| 40 | 建群弹窗 (`group-create`) | `panelHeader` 共享族 | `js/friendGroups.js` | 去除 `.fm-pick-header` 实底横条，改用 `buildPanelPageHeader`（零高悬浮返回钮 + 共享标题胶囊） |
| 41 | 上下文/下拉/确认动作表 (`context-menu`/`dropdown`/`modal`) | `popSheet` 无标题动作表族 | `js/mobile/popSheet.js` / `js/contextMenu.js` / `js/dropdown.js` / `js/modal.js` | 统一经 `mobileSheetBack` 挂 `.mfs-back.mobile-back-btn.g2-fab` |
| 42 | GitViz 手机角钮 (`gitviz`) | 共享圆钮 `.g2-fab` | `js/gitVizView.js` | `.gitviz-corner.g2-fab` 复用共享顶栏位置与 48px `--band-d` 令牌 |
| 43 | 浏览器接管与围观 (`takeover`/`spectate`) | 边界登记（底部工具条归 dock-float） | `js/takeoverModal.js` / `js/viewers/browserTakeover.js` | 底部工具条不动；若独立弹窗打开则走 `mobileSheetBack` 共享返回钮 |
| 44 | 顶部通知胶囊 (`notification-banner`) | 通知胶囊族 | `js/notificationBanner.js` | `#top-overlays > #notification-banner .notif-item` 对齐胶囊圆角 `--ds-radius-pill` 与 `.nf-glass` |
| 45 | 登录提示 (`login-modal`) | 已退役（直跳官网） | `js/activityBar.js` | 手机端无弹窗 DOM（登记留档） |
| 46 | Bot 资料次级页 (`bot-profile`) | `panelHeader` + `mountCornerFabs` 共享族 | `js/botMode.js` | 手机端去遮罩弹窗改为全屏次级页（`.mobile-subpage`）：左 `.mobile-back-btn.g2-fab` + 居中 `.mobile-panel-capsule.nf-glass` + 右上 `mountCornerFabs` 单圆钮保存（名称/像素与图片头像/人设/模型/项目/插件/Soul 已收拢至资料页内），通顶滚动无截断 |
| 47 | 新建 Bot 次级页 (`bot-form`) | `panelHeader` + `mountCornerFabs` 共享族 | `js/botMode.js` | 手机端去遮罩弹窗改为全屏次级页（`.mobile-subpage`）：左 `.mobile-back-btn.g2-fab` + 居中 `.mobile-panel-capsule.nf-glass` + 右上 `mountCornerFabs` 单圆钮创建，通顶滚动无截断 |
| 48 | 转发目标选择器 (`forward-picker`) | 独立全屏模态（无顶部悬浮胶囊/返回钮，顶栏「取消」+ 居中标题） | `js/forwardPicker.js` | 登记免检：手机层全屏 `nf-fwd-overlay.is-mobile`，顶栏使用「取消」钮（`nf-fwd-header-cancel`）与 Esc 关闭，不走 `mobileSheetBack` 悬浮返回胶囊；桌面层 440px 居中实底模态 |
| 49 | 消息多选动作条 (`message-select`) | 边界登记（**态**，非浮层/悬浮钮） | `js/messageSelect.js` | 手机层无悬浮胶囊/返回钮：动作条是窗内常驻条（社媒窗在输入条下方、主会话在 `#input-area` 上方），唯一出口 = 「退出」键 `nf-select-exit`；勾选圆视觉 22px 但触控命中区经 `.mobile-layer .fm-msg-check::after` 扩到 44×44（裁定 2 验收尺）。手机长按呼出消息菜单的触发腿 = `js/messageLongPress.js`（与本表无顶栏冲突） |

### 3.3 顶部统一机检

```
node scripts/check-mobile-top-chrome.mjs              # 静态登记与单源闸（红/绿）
node scripts/check-mobile-top-chrome.mjs --json       # 机器读
node scripts/check-mobile-top-chrome.mjs --root=<dir> # 跑在指定检出上
node tests/mobile-top-chrome.spec.mjs                 # 三档视口 × 深浅色运行时几何闸
```

---

## 4. 手机端统一次级面板、通顶无截断与四角悬浮控件规范（mobile subpage & corner FABs）

> 作者裁定（2026-12-07）：
> 1. 「去掉这样的弹窗界面，而是直接进入次级页面，左上角返回按钮」；
> 2. 「所有的功能按钮都以悬浮在四角的按钮实现，多个按钮自动合并为 bot 右上角那种联合的形式」；
> 3. 「以收藏面板示例，顶部就不能截断，内容要可以从下面透过，然后那个用于切换的按钮可以做成胶囊放在顶部胶囊下方，同时也是可透过的毛玻璃，然后这要落成规则规范、自动化检查」。

### 4.1 四项铁律（S-1 .. S-4）

| 号 | 要求 | 机械口径（静态闸 + 运行时几何闸） |
|---|---|---|
| S-1 全屏次级页推进 | 手机端资料卡、编辑/新建页、工作台详情页均以全屏次级页（`.mobile-subpage`）推入展示，禁止白底遮罩弹窗（`.bot-modal-backdrop`） | `body.mobile-layer` 下 Bot 资料/编辑/新建走 `.mobile-subpage`；桌面端保持原弹窗零改动 |
| S-2 通顶无截断 | 滚动容器必须通顶铺满（`top: 0; height: 100%; overflow-y: auto`），禁止在其上方放置实底横条或 `overflow: hidden` 裁剪容器；仅通过滚动容器内部 `padding-top`（`--mchrome-clear` 或 `--mchrome-clear-seg`）为悬浮控件留出首屏净空 | 收藏页 `.cfp-page-body`、自动任务 `.v2-auto-shell.is-mobile`、记忆页 `#memory-modal` 等不得用流内实底横条或 `overflow-y: hidden` 截断滚动区；向上滚动时内容必须从悬浮控件下方穿过 |
| S-3 四角悬浮控件与多钮自动合胶囊 | 页面功能按钮统一通过 `mountCornerFabs`（`js/components/viewportFabs.js` 单源，`js/mobile/panelHeader.js` 同源重导出）挂载到四角（`--fab-corner-top/right/bottom/left`，手机 48px `--band-d`，20px 图标 `--band-icon`）：同角 1 枚 = `.g2-fab` 圆钮；同角 2–3 枚 = 自动合并为 `.stand-fab-group.is-pill.action-pill-group` 清透毛玻璃联合胶囊（与 `.bot-topbar-pill.bot-mobile-topbar-pill` 同源）；Canvas 底角同侧 `> 1` 颗按钮（含左下 `.canvas-bl-group` 与右下 `.stand-fab-group--br` 批注列表/Note/Ask）强制合胶囊（无内圆边），单侧上限 `<= 3` 颗并保持左右平衡 | 材质单源 `css/glass.css`（`var(--fab-glass-bg)` + `var(--nf-glass-input-filter)` + `var(--fab-glass-border)` + `var(--btn-shadow)`），胶囊最多 3 枚按钮；Canvas 底角左右胶囊与居中 `.mf-dots` 严格零碰撞、零重叠 |
| S-4 二级分段切换悬浮毛玻璃胶囊 | 次级页内的二级分段切换（收藏 `.cfp-tabs`、自动任务 `.v2-seg-bar`、记忆 `.memory-tabs` 等）统一为居中悬浮的圆角清透毛玻璃胶囊（`.mobile-subpage-seg` / `.nf-glass`），置于顶部标题胶囊正下方，外围完全透明不占流 | `position: absolute` 居中悬浮于标题胶囊下方，圆角 `--ds-radius-pill`，材质走 `glass.css` 单源，滚动内容从其下方穿过透出 |
