---
type: spec
status: active
---

# 输入面规范（input surface spec）—— 全站唯一输入框造型

> 作者裁定（2026-11-06 07:44，逐字，附手机端实拍一张）：
> 「这个蓝色输入框怎么到处在显示 我不是说去掉吗 就采用我们主对话窗口这种
> 灰色圆角阴影」
>
> 作者裁定（2026-11-06 07:45，补令，逐字）：
> 「输入框的这个样式也要成为统一标准 不可以出现第二种」
>
> 本文是**「输入框长什么样」的唯一落点**。听到/读到「输入框」，答案就在这一页：
> 灰调玻璃底 + 中性灰细边 + 12px 圆角 + 三档柔影，指针态零环、键盘态一圈内缩压灰环。
> 可执行面 = `scripts/check-input-surface.mjs`（前端门禁链 `make frontend-gates` +
> `make input-surface`）。**改判据改本文，改豁免也改本文**，脚本只是执行器。

## 0. 词条（术语表条目）

| 词条 | 别名 | 唯一落点 |
|---|---|---|
| **输入面**（input surface） | 输入框、输入件、文本框、文本域、下拉、field、composer 内层 | ① 令牌 `--nf-field-*`（`css/stand-tokens.css`）② 类/规则 `.nf-field`（`css/inputSurface.css`）③ 机检 `scripts/check-input-surface.mjs` ④ 本文件 |

一句话标准：**灰调玻璃底 + 中性灰细边 + 圆角 + 柔影；蓝只属于键盘可见焦点，
且永不成块。** 全站只此一档造型。

## 1. 唯一形态（参照物 = 主会话输入框 `#input-bar`）

| 维度 | 标准值（令牌） | 参照物 `#input-bar` | 关系 |
|---|---|---|---|
| 底 | `--nf-field-bg` = `--nf-glass-bg`（亮 `#ffffff8C` α .549 / 暗 `#181c26AD` α .678） | 同一个令牌 | **逐值同源**（不是抄的值，是同一条令牌） |
| 边框 | `--nf-field-border` = 1px solid `--nf-field-border-color`（正文色 14% 混色） | `--nf-glass-border-color`（白光边 35% / 暗 6%） | **刻意偏离**：参照物的白细边落在面板上是看不见的；作者要「灰调」，故选正文色混色，两主题自适应、永不为品牌蓝 |
| 圆角 | `--nf-field-radius` = `--ds-radius-xl`（12px） | `--ds-radius-shell`（20px） | **刻意偏离**：20px 落在 32px 高的单行输入上会读成胶囊；12px 是「条状容器」档，形状语言与外壳同族 |
| 阴影 | `--nf-field-shadow` = `--nf-glass-shadow`（顶缘内高光 + `0 2px 8px` + `0 8px 24px`） | 同一个令牌 | **逐值同源** |
| 内距 | `--nf-field-pad-y` 6px / `--nf-field-pad-x` 12px | `--ds-space-1h` / `--ds-space-3` | **逐值同** |
| 字号 | `--nf-field-fs` = `--ds-fs-row`（13.5px）/ 行高 `--nf-field-line` 1.4 | `#input` 内层 13.5px / 1.4 | **逐值同** |

两条「刻意偏离」都有同一类理由：**参照物的某一项是为「68px 高的浮条外壳」调的，
不是为「32px 高的输入件」调的**。比例不匹配时照抄数值得到的不是同一形态，
而是同一组数字；故边框改中性灰、圆角下调一档，其余四项逐值照收。

## 2. 三个变体（同一标准的三种用法，不是三套造型）

| 变体 | 用于 | 拿到什么 |
|---|---|---|
| `.nf-field`（盒式） | 独立输入件：设置项、表单、弹窗输入、卡片输入 | 完整的底 + 边 + 圆角 + 影 + 内距 + 字档 |
| `.nf-field--bare`（裸件） | 嵌在**已成形的容器**里的输入：主会话输入条、ask 输入条、记事本、画布查找条、wiki 搜索胶囊、邮件收件人/主题行、提醒行内输入与描述（`.reminder-inline-input` / `.reminder-inline-desc`）、todo 行标题、移动端搜索框、delegate 弹窗头部模型切换（`.bgagent-model-switch`，裸件 + 下拉双登记） | 无底、无边、**圆角显式 0**、无影、无环（外壳给材质与几何，内件只留字） |
| `.nf-field--select`（下拉） | 原生 `<select>`：`.ud-select` / `.wg-switch-select` / `.cfg-select` / `.mp-add-select` / `.bgagent-model-switch`（delegate 弹窗头部，裸件成员身份取无底无边） | 盒式 + 原生箭头（`--nf-field-caret`，只由 `currentColor` 组成，不引入第二色） |

**裸件为什么必须是 0，不能 `inherit`**（2026-12-12 作者实拍报障「canvas 输入框阴影好像是
圆角导致文字有些会被遮挡」的根因）：`inherit` 的解析对象是**直接父节点**，而裸件内距恒为
0（文字贴左缘）、`overflow` 非 visible ⇒ 继承到的那个圆角会被 Chromium 当成**内容盒裁剪
形状**，把首字左下角与 IME 下划线左端按圆弧切掉。实测同一条声明在三个宿主上读出三个值：

| 宿主 | inherit 解析结果 | 实测被裁的字形像素（改前） |
|---|---|---|
| `.ask-input textarea`（父 = `.ask-input`） | 20px | 13 px（暗）/ 12 px（亮） |
| `.note-body textarea`（父 = `.note-body`） | 12px | 11 px |
| `#input`（父 = `#input-wrap`） | 0px | 0 px |

同一个标准、三个结果 —— 这就是「不统一」的机械来源，也是同一屏上「有的输入框裁字、有
的不裁」的原因。故裸件一律显式 `border-radius: 0`：圆角是**宿主外壳**的身份，裸件不持有
几何（机检 I7）。

**元素级兜底**：`css/inputSurface.css` 的第一条规则按**元素种类**收编全部文本输入件
（`input:not([type])` 与 text/text-search/password/email/number/url/tel/date/time/
datetime-local/month/week、`textarea`、`select`）。新增一个 `<textarea>` 不需要谁
记得加类 —— 它出生就是标准形态。裸件成员在标准文件里以**具名成员表**列出。

## 3. 焦点只有两个通道，无障碍不丢

| 通道 | 表现 | 实现 |
|---|---|---|
| 指针（鼠标点进来 / 触屏点） | 那根灰线压深一档（14% → 26% 正文色混色）；**外壳上不画任何框/环**（作者令 2026-12-12 01:48 逐字否掉「圆的、聚焦的灰色框」）；按住**可输入区域本身**（`:active`）期间，该区域出现一层柔和圆角灰底，松手即撤（范围见 §3.1） | `:focus` + `html[data-nf-modality="pointer"] … :focus-visible { outline: none }` + 本文件「按下反馈」段（`--nf-field-press-tint` / `--nf-field-press-radius`） |
| 键盘（Tab 进来） | 2px 内缩描边环（`outline-offset: -1px`，压在框体自己的边上 = 读作「边框加粗」），色 `--nf-focus-ring` = 品牌蓝 45% + 正文色的**压灰混色** | `:focus-visible` + `html[data-nf-modality="keyboard"]`（由 `js/focusModality.js` 写 `data-nf-modality`） |

### 3.1 按下反馈：只有可输入区域发灰，柔和圆角 + 安全内距，绝不进文字

作者令（2026-12-12，逐字，按时间序）：
- 00:04「统一一下我们的输入框的这个圆角和点击的阴影响应吧 阴影响应可以是圆角但是
  不能遮挡文字 只是一个响应而已」；
- 01:48「不是，我不要那个圆的、聚焦的灰色框。我说的是点击输入框，也就是在可输入区域
  的时候，有一个灰色的反馈，那个阴影才是那一个」；
- 09:43「我要的发挥是可输入区域的发挥，就像那个主输入框那样」；
- 09:48（交互卡确认）「就是绿框这个位置，按这个改（推荐）」；
- 同日追加全局标准：「对，全局把这个框优化一下，变成有点圆角。现在主输入框也是直角的，
  记得统一一下标准，让所有这种反馈都统一到一个行为，要有自动化检查，并写进我们的规范里面」。

⇒ 三轮修正合成**唯一一条现行口径**：按住**可输入区域本身**时，该区域出现一层**柔和圆角**
的灰底；范围**只到可输入区域**（底栏工具区 / 发送 / 附件 / 状态胶囊不参与）；松手即恢复；
聚焦态零框零环；全站同一套令牌、同一段规则、同一份机检。

| 约束 | 判据（可执行） |
|---|---|
| 落点 = 可输入区域本身 | 按下规则的选择器最右复合选择器必须是输入件（`input`/`textarea`/`select` 或 `.nf-field` 等）—— 机检 I7③ ①：外壳（`.ask-input`/`#input-bar`/`.note-body`/`.fm-input-bar`/`.nf-findbar`/`.ta-reply-input`/`.ta-qd-answer-input`/`.tfl-hit-replyrow`）出现在按下规则里即红（那就是"整个外壳连底栏一起发灰"，09:43 令否掉的形态）。 |
| 范围只到可输入区域 | 运行时像素判据（`tests/input-radius-focus-clip.spec.mjs` S3「发灰范围 = 仅可输入区域」）：可输入区域矩形之外**零覆盖级变化**（逐通道 ≥48），且弱差异 ≤ 区域外面积 10%（唯一的合法透光 = 与可输入区域贴着的半透明玻璃胶囊经 backdrop-filter 采到那 8% 灰）。实测：主会话 0 px、Canvas Ask 0 px、盒式件 0 px；记事本 7190/102480 = 7%（状态条玻璃透光，无覆盖级变化）。改前（画在外壳上）同一条判据 87436 / 182570 / 52389 px 转红 —— 与作者 09:43 的观感一一对应。 |
| 形状 = 统一柔圆角（禁直角） | 令牌 `--nf-field-press-radius`（= `--nf-field-radius` = 12px 档，与盒式件同值）。机检 I7③ ② 要求按下规则写 `border-radius: var(--nf-field-press-radius)`；⑤ 沿 `var()` 链解出最终值，< 4px（直角/微角）即红。运行时 S3 读计算值断言 = 12px。 |
| 安全内距 ≥ 圆角（绝不裁字） | 圆角是**圆弧**，弧的侵入深度必须小于内距：`.ask-input textarea` / `.note-body textarea` 的零内距在本标准里改由「可输入区域的安全内距」段供给 `--nf-field-pad-y/-x`（6/12）；`#input` / `.fm-input` / `.nf-field` 宿主本就 ≥ 6/12。S3 断言 `padding-left ≥ radius ∧ padding-top ≥ 0.4×radius`，S2 断言「圆角强制归 0 前后文字行盒零像素差」，S3 断言按住时文字行盒内零强差异 —— 三层像素判据叠起来，`ibbb` 首字与 IME 下划线不可能被圆弧擦到。 |
| 颜色 = 单源平色 | `--nf-field-press-tint` = 正文色 8% 平色（两主题同观感、零渐变、零裸色值、零品牌色）。机检 I7③ ③：按下规则的颜色必须取该令牌。 |
| 按住态只许三个长写 | 机检 I7③ ④：`background-color` / `border-radius` / `-webkit-tap-highlight-color`，冒出 `outline*`/`box-shadow` 即红（那是"框"或第二份材质）。 |
| 零常驻 | S4：松手后 `outline=none`、灰底与按压圆角回到静息值、可输入区域内外逐像素回到按下前。 |
| 一个动作一个反馈 | 按住 = 可输入区域灰底；键盘聚焦 = 内层件环（§3 键盘通道）。不叠第二层。 |

**为什么不是 `outline` / `box-shadow` / 外壳内影**：outline 一定读作"框"（01:48 令否掉的正是它）；
`box-shadow` 的影令牌按宿主分属 `glass.css`（`--cv-shadow`）与本文件（`--nf-field-shadow`），
改影就得把每个宿主的影整条重抄 = 第二份材质；画在外壳上则必然连底栏一起发灰（09:43 令）。
`background-color` + 圆角只改可输入区域自己的那一层像素，静息态与 base 逐值相同
（input-surface / focus-ring / glass 门禁读数一致）。

**行内微输入不参与（照实记）**：`.to-input` / `.subject-input` / `.reminder-inline-input` /
`.tfl-row-title-input` / `.mh-search-input` / `.sf-field-input` / `.fm-search-input` /
`.bgagent-model-switch` 这类行内改名/搜索胶囊仍是裸件（内距 0，靠外壳成形），按下即进入
编辑态、没有可发灰的富余空间；给它们加圆角会因为没有内距而开始咬字（本文件原始缺陷的
同一形态）。故它们**不参与**按下反馈，登记在 §6 例外清单（行为差异有据可查，不是漏改）。

**键盘环为什么不进安全区**：环走内缩档（`[\|offset\|, \|offset\|+width]` = [2,4] px），
必须整体小于「外壳边框盒 → 内层件内容盒」的净空；`check-focus-ring` F2 把内缩 2px 钉成
唯一几何（作者批过的 B 案：环读作「边框加粗」，不外扩占位）。若将来有人把 `.ask-input` 的
4px 内距改小，S3 的净空判据会立刻转红，不必等人眼去发现。

为什么必须有那一层 JS：浏览器把**文本输入件**的 `:focus-visible` 口径定成「永远是」，
鼠标点一下也算键盘可见焦点 —— 纯 CSS 做不到「点进去没有环、Tab 进去有环」。
`focusModality.js` 只写一个 `data-` 属性（`pointerdown` → pointer，`Tab` → keyboard），
焦点可见性仍完全由 CSS 决定；**它没加载时环照样在**（`:focus-visible` 兜底），
所以键盘可达性不依赖 JS。

对比度（WCAG 1.4.11 / 2.4.11 门槛 3:1，只针对**键盘档**那圈内缩环；按下灰层是装饰性
反馈，不承担可见性义务）：

| 档 | 环色 vs 输入框底 | 读数 |
|---|---|---|
| 亮 | `--nf-focus-ring` vs 输入框合成底 | 见 §5 实测表（> 3:1） |
| 暗 | 同上 | 见 §5 实测表（> 3:1） |

## 4. 判据（可执行面 = `scripts/check-input-surface.mjs`）

| 判据 | 绿的条件 | 红的样子 |
|---|---|---|
| I1 令牌单一源 | `--nf-field-*` 只在 `css/stand-tokens.css` 定义 | 别的文件里冒出 `--nf-field-xxx:` |
| I2 造型单一源 | 输入面选择器上的 `background*` / `border*` / `border-radius` / `box-shadow` / `outline*` / `backdrop-filter` 只出现在 `css/inputSurface.css` | 组件自写「底 + 边 + 圆角」三件套（第二套在长） |
| I3 数值单一源 | 标准文件里输入面规则的造型值都取 `var(--nf-field-*)` | 标准文件里写死 `#fff` / `8px` / 阴影字面量 |
| I4 蓝不进输入面 | 输入面规则里没有 `--btn-focus-ring` / `--nf-focus-ring` / `--ds-focus-ring` / `--sapphire*` / `--glass-etched-border-focus` 与蓝字面量 | `border-color: rgb(var(--sapphire) / .45)`、`outline: 2px solid var(--nf-focus-ring)` |
| I5 JS 注入面 | 没有对输入件内联写 `border*/background*/borderRadius/boxShadow/outline` | JS 里 `el.style.border = …` 造第二套 |
| I6 豁免纪律 | 例外清单表每行都有具名选择器 + 判据号 + 理由（空理由 = 红）；缺表 = 红 | 「反正就这一次」的自留造型 |
| I7 文字安全区 / 按下反馈 | ①输入件的 `border-radius` 不写 `inherit`；②裸件成员显式零圆角（`var(--nf-field-bare-radius)` 或 `0`）；③按下反馈：落点必须是可输入区域本身（外壳选择器出现在按下规则 = 红）、形状取 `var(--nf-field-press-radius)`、颜色取 `var(--nf-field-press-tint)`、按住态只许 `background-color`/`border-radius`/`-webkit-tap-highlight-color` 三个长写；④两枚令牌必须在 `stand-tokens.css` 定义，且 `--nf-field-press-radius` 沿 `var()` 链解出的最终值 ≥ 4px（禁直角） | `border-radius: inherit`（同一条标准在不同宿主读出 20/12/0 —— 裁字与「不统一」的同一来源）；裸件写非零档位；按下反馈画在 `.ask-input`/`#input-bar`/`.note-body` 这类外壳上（底栏连坐发灰）；按住态补 `outline`/`box-shadow`（= 作者否掉的「框」/第二份材质）；按压区直角或写死 `0`/字面量；令牌缺失或按下规则整个丢了 |

**判据盲点（照实记，不装作没有）**：I2 的输入面判定看「最右复合选择器的元素名或
类名末段（input/textarea/select）」，因此①容器类（`.wg-search` 这类外壳）不在判据内
——本批已把它们里**会变蓝的** `:focus-within` 逐条摘除，但没有机器判据盯着新长的一处；
②以别名类名包装的输入件（外壳 `<div class="my-box">` 内嵌裸 input 且造型写在 div 上）
不在判据内 —— 这一缺口由「新增面必须先在三层登记」的流程纪律兜，写在这里是为了让
下一个人知道往哪儿补，而不是以为门禁万能。

## 5. 实测读数（本批改前 / 改后）

> 装置：`tests/input-surface.spec.mjs`（零端口，真 Chromium，`page.route` 从磁盘服务
> `src/main/resources/web`）。改前读数用 `NEBFLOW_WEB_ROOT` 指向 `git archive` 出来的
> 前一版树，同一夹具、同一视口。

| 面 | 维度 | 改前 | 改后 |
|---|---|---|---|
| 记事本多行输入（`.note-body textarea`，手机 375 档） | 边框 | 2px `rgb(45,102,214)`（蓝） | 0px（裸件，外壳供材质） |
| 同上 | 键盘/指针态 | 两者都是整圈蓝框 | 指针 0 环；键盘内缩压灰环 |
| 设置 API Key 输入（`.secrets-input`） | 边框色 | `rgba(91,127,191,.10)`（蓝灰 etched） | 正文色 14% 中性灰 |
| 同上 | 圆角 / 阴影 | 8px / none | 12px / `--nf-glass-shadow` 三档栈 |
| 主会话输入框（`#input-bar` + `#input`） | 参照物（未改） | 玻璃底 / 20px / 三档栈 | 同（标准以它为基准） |

### 5.1 本批（input-radius-focus-response 2026-12-12）改前/改后实测

装置：`tests/input-radius-focus-clip.spec.mjs`（真 Chromium，零端口，指针事件为 trusted，
故 `data-nf-modality="pointer"` 由产品 `js/focusModality.js` 真实写入；暗/亮双主题）。
三列读数分别对应三条判据：
- 「裁字像素」= 文字行盒区域内「现状」与「该件圆角强制归 0」两帧的差异像素数（圆角裁字
  必然产生差异；零 = 圆角没碰字）；
- 「按下灰底」= 真 `mouse.down` 按住期间该件 `background-color` 的读数（单个半透明灰 =
  单源令牌生效；透明或静息值 = 没有反馈）；
- 「范围外变化」= 可输入区域矩形之外的差异像素 / 覆盖级差异像素（S3「发灰范围」判据；
  0 = 底栏/发送/附件/外壳边缘完全没被波及）。

| 面 | 裸件圆角（改前 → 改后） | 裁字像素（改前 → 改后） | 按下灰底（改前 → 改后） | 范围外变化（改前 → 改后） |
|---|---|---|---|---|
| Canvas Ask 输入条（报障现场） | 20px（inherit 自 `.ask-input`）→ **0** | 13（暗）/ 12（亮）→ **0** | 无 → `color(srgb … / 0.08)`（单源灰底）；按压圆角 12px；内距 6/12 | 87436（整壳连底栏发灰）→ **0** |
| 主会话输入条 `#input` | 0px → 0 | 0 → 0 | 无 → 单源灰底；圆角 12px；内距 6/12 | 182570 → **0** |
| 记事本输入条 | 12px（inherit 自 `.note-body`）→ **0** | 11 → **0** | 无 → 单源灰底；圆角 12px；内距 6/12 | 52389 → 7190（= 区域外 7%，状态条玻璃经 backdrop-filter 透光；**零**覆盖级变化） |
| 盒式输入件（`.nf-field`） | 12px → 12px（盒式档不变） | 0 → 0 | 无 → 单源灰底；圆角 12px（= 静息同档）；内距 6/12 | 无反馈 → **0** |

同一份 spec 的三档读数（同一夹具、同一视口、暗亮各一遍）：

| 树 | 结果 |
|---|---|
| 本批（可输入区域灰底 + 柔圆角） | **128 通过 / 0 失败** |
| 上一版 `ec93b0e4b`（灰底画在整块外壳上） | **108 / 20** —— 红在这三条新判据上：`按住时可输入区域自身铺了柔和灰底`（外壳铺的，区域自身仍透明）、`按压反馈区是统一柔圆角档`（0px 直角）、`发灰范围 = 仅可输入区域`（87436/182570/52389 px 外溢，正是作者 09:43 的观感） |
| 改前树 `91505015`（base） | **92 / 36** —— 另有 S1 形状档 / S2 裁字（13/12/11 px）转红 |

即：判据既咬得住"有没有反馈"，也咬得住"反馈画在哪个范围、什么形状"——上一版被判红的三条
与本轮作者的三条指令一一对应。

**判据阈值的诚实记录**：S3 的「不遮字」阈值最初写成「三通道和 >60」（沿用 T2 时代的经验值），
在浅色主题下把灰底本身的 `255 → 232`（三通道和 69）误判成"遮字"，实测 1566 个假阳性 ——
已改成逐通道 ≥48：灰底最强也就 23/通道，而任何一次「字被盖住/被切掉」都是 ≥100/通道。
这不是放水，是把阈值按「背景级 vs 内容级」分离（写在 spec 源码同一处注释里）。

（完整逐项读数与截图见批报告；本节只留结论性对照。）

## 6. 例外清单

**造型豁免仅 2 条；行为豁免 1 类。** 例外 = 「这不是输入件」或「这类件没有可发灰的
富余空间」，不是「这个输入件的造型不一样」—— 后者一律改回标准，不开豁免口子。

| 选择器片段 | 判据号 | 理由 |
|---|---|---|
| `.canvas-ref-select` ⇢ css/split.css | I2 | 它是 `<select>` 但形态是 canvas 右下 48px 悬浮圆钮（音色/参照物选择），材质归 `css/glass.css` 圆钮级浮件档、圆角 50% 是钮的身份；把它改成输入件盒式等于把钮改成框 —— 不是输入面，故登记豁免。 |
| 行内微输入（`.to-input` / `.subject-input` / `.reminder-inline-input` / `.reminder-inline-desc` / `.tfl-row-title-input` / `.mh-search-input` / `.sf-field-input` / `.fm-search-input` / `.bgagent-model-switch` / 手机档行内输入） | I7③ | 不参与按下反馈（§3.1 末段）：它们是内距 0 的裸件、靠外壳成形，行内没有可发灰的富余空间；给圆角就会因缺内距开始咬字。行为差异在此登记，属**已知且有据**，不是漏改。 |
| `.ask-dock.closed .ask-input` ⇢ css/ask.css | I2 | 收起态 ask 面的「种子」= 48px 正圆钮（`--ask-seed-size` = fab 同尺寸），border-radius 50% 是钮的身份而非输入面造型（与 `.canvas-ref-select` 同性质）；开放态造型不在本规则（closed 档仅形变种子）。 |

## 7. 落点索引

| 面 | 文件 | 说明 |
|---|---|---|
| 设计令牌单一源 | `src/main/resources/web/css/stand-tokens.css` | `--nf-field-*` 段（唯一出生地） |
| 唯一标准（造型 + 焦点/按下态） | `src/main/resources/web/css/inputSurface.css` | 元素级兜底 + 三个变体 + 键盘环通道 + 「按下反馈」段（`--nf-field-press-tint` / `--nf-field-press-radius`，只在 `:active`，落点 = 可输入区域本身）+「可输入区域的安全内距」段 |
| 输入嫌体 | `src/main/resources/web/js/focusModality.js` | `html[data-nf-modality]`（pointer / keyboard） |
| 机检 | `scripts/check-input-surface.mjs` | `make frontend-gates` / `make input-surface` / `--inventory` / `--json`（I7①inherit ②裸件零圆角 ③按下反馈落点/圆角令牌/灰底令牌/只许三长写/圆角沿 var 链非零） |
| 实测装置 | `tests/input-surface.spec.mjs` | 改前/改后对照 + 指针态/键盘态对照截图 |
| 裁字/响应实测装置 | `tests/input-radius-focus-clip.spec.mjs` | S0–S6 像素判据（圆角零裁字、可输入区域灰底可见且圆角=12px、发灰范围仅限可输入区域、不遮字、松手零残留、零形变）；`NEBFLOW_WEB_ROOT` 可指向改前树 / 上一版树验红 |
| 实拍取证脚本 | `tests/_capture-input-radius-closeup.mjs` | 首字特写 / 外壳全景 / 按住态 / 松手态 ×（Canvas Ask + 主会话输入框）× 暗亮（CDP `Input.imeSetComposition` 复现组字期 IME 下划线） |
| 规范正文 | 本文件 | 词条、形态、变体、焦点、判据、例外 |

相关：[[glass-spec]]（输入面的底与影来自毛玻璃标准，本文件不重复其配方）；
[[flat-button-spec]]（同族的按钮规范，共用「禁自造厚度」的纪律）；
[[design-tokens-ledger]]（几何刻度正文：圆角/间距/内距/字号）。
