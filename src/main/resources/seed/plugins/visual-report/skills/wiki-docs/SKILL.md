---
name: wiki-docs
description: 项目文档库（vault）契约：文档写进 <dataRoot>/projects/<项目>/.stand/docs/，词条靠块锚与 wikilink 可引用，结论先行、图由工具真实渲染后随文档存放；随包带条款校验器。
---

# wiki-docs — 项目文档库契约

项目交付文档（调研 / 复盘 / 设计说明 / 取证记录）写进项目文档库 vault：
`<dataRoot>/projects/<project>/.stand/docs/`（**项目注册目录**，与 `project.json` 同级——
不是工作区仓库的 `docs/`；作者裁定 2026-11-03）。附件落 `<vault>/attachments/` 或
`<vault>/assets/`，一律 vault 相对路径引用。

两个面同时成立：**词条面**（块锚定义 + wikilink，全库可按名引用——核对器的重点）与
**阅读面**（读者十秒拿到答案：结论先行、依据可见、一图一事、每部分一张卡）。

## 强制条款（可机检；违反即返工）

条款 ①–⑬ 是作者令（2026-10-21 起逐批追加），不是写作建议；机器面 =
`scripts/check_wiki_docs.py`（Python 3 标准库，零依赖）。条款 ⑤ 的围栏**存在性**与
⑪ 的图**风格**判据在人工侧（校验器只判图注）。

1. **Obsidian 格式（R1）**：frontmatter（`type:` / `status:`）+ `[[wikilink]]` 引用 +
   vault 目录约定。`[[名]]` / `[[doc#标题]]` / `[[doc#^块锚]]` 是词条注册表与引用解析
   **唯一**认的语法——换成 markdown 链接，词条就断。
2. **引用你依据的文档（R2 broken-link/broken-anchor/broken-block）**：断链是缺陷；
   零出链且零入链的孤儿文档自写作风格批 v2 起只提示（连线密度服务图谱，词条面由 R3/R4 承担）。
3. **概念首现必释或必引用（R3）**：首次出现给一句话定义，或 `[[glossary#^块锚]]`；
   同一概念不得在多篇文档各写一份定义（词表是唯一定义源）。
4. **词条注册（R4）**：词条 = 带块锚的定义段（词表条目或 `## 词条` 里的 `^term-<slug>` 段），
   名 = ` —`/`：` 分隔符之前的文本；同文档内词条名唯一；标签形态见下「词条声明」。
5. **卡片面（无校验器规则，人工侧）**：每个 ```` ```human ```` 围栏渲染成一张卡片，围栏外
   内容折进抽屉。开篇卡写：结论（≤3 行）→ 关键数字（3–7 个）→ **关键图与图注** →
   待你决定的事；文档有几个部分就有几张卡。卡片里说人话：不许黑话（`Impression`/`人面子`
   一类见条款 ⑨），必须保留的术语写成 `[[词条名]]`。
6. **图随文档走（R6 / R17 / R18）**：文档里的图必须是 vault 内真实文件（`attachments/` 或
   `assets/`），引用写成 vault 相对路径并**带目录**（`![[assets/<批>/x.png]]`）。渲染器
   `imageCandidates()`（`web/js/viewers/markdown.js:965`）只找六格——文档同目录 / vault 根 /
   `<vault>/{attachments,assets}/` / `<docdir>/{attachments,assets}/`，**不递归子目录**；
   裸文件名 `![[x.png]]` 在二级目录时六格全落空（R17），卡片体里同理（R18，卡体是内容不是代码）。
   禁用：绝对路径 / `~` / `file://` / 越出 vault 的 `../` / http(s) 图床 / 会消失的位置
   （`reports-evidence/`、worktree、`/tmp`、`~/.stand/uploads|evidence`）。行内豁免
   `<!-- wiki-img-exempt: 理由 -->`（同行或紧上一行，理由非空，逐条计数，无整文件豁免）。
7. **彩色克制（R7）**：一篇 ≤4 处（建议 ≤3），只准三个语义色（下表），单处 ≤120 字符；
   一般强调用加粗。HTML 成稿自带 CSS，不在本检查面。
8. **缩写首现展开与英文全拼硬规范（R9 abbrev-expansion）**：全大写 2–6 字母 token 与带点专有缩写
   （`E.C.`）及领域英文缩写，**每个缩写都必须标注完整英文全拼**，在文档首次出现处按
   `中文名（完整英文全拼，缩写）` 给出中文释义与完整英文全拼并挂词条（如
   `[[GCR|银河宇宙线（Galactic Cosmic Ray，GCR）]]`），严禁仅写缩写或仅写中文而省略英文全拼。单位与通用技术词走文末允许清单标记块（允许清单住本文件，
   不住脚本）。围栏代码、行内代码、URL、文件名、标题行、`human` 围栏内不扫。
9. **平实语言（R10 plain-language）**：能用平实动词+名词说清的，不用抽象名词包裹
   （「先写结论，再写细节」而不是「采用结论先行的叙事结构」）。禁用词表是文末
   `wiki-plainwords` 标记块，命中报 `文件:行` + 替换建议；围栏与行内代码不扫。
10. **结论先行、依据可见（R11 doc-structure / R16 detail-fold）**：总结论一段在最前，
    每个 `##` 章节首行是一句加粗结论（≤80 字符）；关键依据、反证、限制直接写在正文，
    只有原始过程记录可以折进 `<details>`（`<summary>` 后必须空一行，否则里面的 markdown
    不解析；`> [!note]-` 折叠在非 Obsidian 面退化成引用，不用）。结构节（词条 / 附录 /
    参考文献 / 变更记录 / 目录 / glossary / references / index）免分点结论。
11. **图只画形状，解释进图注，且必配「图件四要素 + 人话速记表」（R12 image-caption，2.0.3 升级）**：图内只有轴标签、刻度、每行 ≤ 一行的
    短图例，最多一个短标注；灰阶 + 虚实线区分系列，无网格、无图内标题。图注紧跟图下一行
    （`图 N …`，一句结论，≤120 字符；超限报 `image-caption-long`），正文按「图 N」引用而不写路径。
    alt 文本描述图像、图注给结论，两者都要。**每张插图下方必须紧邻配齐「图件四要素」**：
    ① **图意**（横纵轴物理量、单位与仿真/测量基准前提）；② **逐曲线/图例条件解码（强制项）**——凡图例中出现的每一条曲线、每一组柱状条、每一个内部方案代号或简写（如 `Scheme A/B`、`V0 shell`、`V2+DOI`、`P0/P1`、`D0/D1/S0/S1`、`p/e-/n`、`gamma FP`、`n eff`、`HG/LG`、`ISO` 等），必须在图下「图例与曲线条件解码」中逐条一一对应写成完整中文人话（明确：几何/材料方案 + 粒子类型 + 触发/算法/门槛条件），严禁未解释的内部代号、未展开实验分组编号或裸英文简写；③ **整体趋势**；④ **拐点/峰谷原因**。
    **「一句话人话翻译 + 对比速记表」硬要求（2.0.3 新增）**：凡是多子图、多指标或多方案对比图，图下说明**必须附带一张「一句话人话翻译 + 对比速记表」**（包含：子图/指标名、一句话大白话翻译、各曲线/方案的直观对比表现）——用接地气的大白话一句点透物理直觉，不端着、不掉书袋。标准示范表：

    | 子图 | 指标名称 | 一句话翻译 | 中子（反冲质子 · 蓝线） | $\gamma$（康普顿电子 · 红线） |
    |---|---|---|---|---|
    | (a) | 局部最大 $dE/dx$ | 最狠那一脚踩多重 | 高（向右拖长尾） | 低（挤在 ~0.2 MeVee/mm） |
    | (b) | 全局 $E_{\text{sum}}/L_{\text{MST}}$ | 全程平均有多浓 | 高（整体右移） | 低（偏左集中） |
    | (c) | 3D PCA 线性度 | 脚印走得直不直 | 极直（紧聚近 1.0） | 较弯/分散（向左拖尾） |
    | (d) | TDC 表观速度 $\beta_{\text{app}}$ | 两点间是不是光速 | 慢（远低于 1） | 近光速（在 $\beta_{\text{app}}\approx 1$） |
    基准 = DOSTEL `figures/20261103_cabin_neutron_
    energy_weight_flux/` 那批（参数单源 `figures/20261103_neutron_energy_weight_flux/scripts/fig_style.py`：
    DejaVu Sans、9.4×6.2 in @330 dpi、四边 inward 刻度、无网格无标题、灰阶 #000/#3F3F3F/#6E6E6E/#9A9A9A/#C4C4C4 + 虚实线）。
12. **只许引用词条（R13/R14/R15）**：引用指向**词条**，不指向文档、不指向裸路径。合法形态：
    `[[词条名]]` / `[[词条名|显示名]]`、`[[doc#^term-slug]]` / `[[doc#Heading]]`、图片直接嵌入
    （`![[a.png]]` / `![](…)` / `<img src>`）或可点击（`[说明](attachments/a.png)`）。违规：
    正文裸 `.md` 路径、指向文档的 markdown 链接、无锚 `[[X]]` 解析到文档而非词条、纯文本图片路径、
    既非文档也非词条的 `[[Name]]`。行内代码与围栏代码豁免；行内 `<!-- wiki-term-exempt: 理由 -->`
    可豁免该行（计数显形，无整文件豁免）。
13. **以图为主（R19 image-required，人工侧判语义）**：新文档至少一张真图，声明
    `<!-- data-breakdown -->` 的至少两张且表达不同可靠关系。图必须是**工具真实渲染出的文件**
    （见条款 ⑭），渲染失败等于没有图；没有可靠第二关系就停手问作者，不造数、不自免。
14. **交付文档不得用 mermaid 作图（R23 doc-mermaid，作者令 2026-12-05 19:07）**：mermaid
    只给**主会话聊天回复**用（聊天面能把它渲成 SVG）；**子智能体交付的文档**里 mermaid 围栏
    不算图——文档的图必须由工具真实渲染成文件后嵌入。路线：
    - 结构 / 流程 / 架构 / 分层 / 拓扑（彩色区块 + 引线 + 虚线分组容器）= `graphviz dot`：
      `skills/core/scripts/arch-diagram.py --spec plan.json --out <vault>/assets/<批>/arch.svg`
      （脚本在 `skills/core/scripts/`，`--demo` 有自带三层示例；无 graphviz 时先落 `.dot` 并报缺装）；
    - 数据图 = matplotlib；电路 = schemdraw；时序 = wavedrom；分子 = rdkit；地图 = cartopy；
      交互 3D = three.js（经 motion-toolkit）。全表见 `skills/core/SKILL.md` §1。
    - 渲染后把文件放进 vault，写 vault 相对路径 + 图注（条款 ⑥⑪⑬），交付文本记录「渲染工具 + 版本 + 输出路径」。
    生效面：文件名时间块 ≥ `20261205_190700` 的文档硬判，此前存量只打 advisory
    （`--strict-style` 不追溯提升——这条只判本令之后写下的文档）。

### 词条声明（R4 term-format / term-tag-missing）

词条只有两个声明面，都来自正文块锚（**frontmatter 不声明词条**——双真源必漂移）：

```
## 词条

- DCL（DOMContentLoaded 事件） — 浏览器首次可交互的时间点。 #proj/stand #topic/term-index ^term-dcl

- 归因结论 — 本批缺陷由配置漂移引入，不是代码回归。 #proj/stand #topic/incident #ctx/release ^term-attribution
```

- 名 = 分隔符（` —` / `：` / `:`）之前的文本；无分隔符不是词条；同文档内唯一。
- 标签一行固定顺序：**恰好一个** `#proj/<slug>` + **至少一个** `#topic/<slug>` + 其余
  `#<facet>/<value>` 自由；位置在定义文字之后、`^term-<slug>` 之前——块锚必须是行尾，
  写在锚后面等于没写（`term-tag-missing`）。标签只是装饰，不产生别名。
- `[[名]]` 解析优先级：vault 相对路径 → 全库唯一 basename → 词条注册表（词表命中优先于
  `^term-*`）→ 仍未命中即悬空。`[[名]]` 同级多命中不猜。
- 引擎侧消费面：`GET /api/wiki/term?name=…&project=…`、文档节点的 `terms[]`；
  本 CLI 侧：`tools/stand-terms`（见下「词条走 CLI」）。

## 文档命名（R5，作者裁定 2026-11-04 18:12）

- 阶段件：`<topic>__<YYYYMMDD>_<HHMMSS>[__<chainId>].md`——topic 前置、时间块后置；
  同秒冲突在时间块后接 `-<n>`；`__<chainId>` 只在确有产出链时带，不得编造；语言后缀留最后。
- 活文档：`<topic>.md`，无时间块。`topic` = 小写 kebab（英/拼音）或原样中文，一句话说清
  文档是什么；`report` / `doc` / `notes` 这类空词不得单独成题；同系列共用 topic 前缀。
- 时间打头的旧制名判违规；**存量文档不改名、不搬动、不追改**。
- 子项目 vault：`<vault>/<sub>/docs/` 自成一级，跨级引用写 `[[<sub>/docs/topic.md]]`；
  逐级独立校验 `--include-subvaults`。

## 词条走 CLI（本包不提供 MCP 工具）

本插件只有 skills，没有 `mcp.json`（`stand plugin list` 的 `mcp:` 列为 `-`），所以挂载后
**不会多出任何工具**——这是协议事实，不是故障。词条能力由 CLI 与引擎侧接口承担：

```
tools/stand-terms rebuild|list|show|doc|refs|stats   # 词条索引库（默认 <data_root>/wiki-index/terms.db）
python3 <本skill>/scripts/check_wiki_docs.py --dump-terms   # 词条机器出口（JSON，纯导出、exit 0）
```

## 交付前校验

```
python3 ${SKILL_DIR}/scripts/check_wiki_docs.py --project <project> --glossary glossary.md
```

- 交付件必须**零新增违规**（exit 0）；存量违规不算本批通过——改到哪篇修哪篇。
- 退出码：0 干净 / 1 有违规 / 2 用法错误。`--json` 取机器可读清单，`--graph out.json`
  导出 `{nodes, edges}`（与 `WikiIndex.scala` 同形），`--dump-terms` 导出词条注册表。
- 生效面：R7–R9 用 `--style-since` / frontmatter `style:` / `--strict-style`；R10–R12 用
  `--style-since-v2`；R17–R18 用 `--image-since`；R19/R21 按 `scripts/legacy-docs.txt`
  基线清单分新旧（清单 = `projects` 相对路径，一行一条；`# ignore: <前缀>` 整前缀按存量算；
  条目指向不存在的文档由 R22 报）；R23 按文件名时间块 ≥ `20261205_190700` 硬判。
  存量命中一律 advisory（打印、计数、不改退出码）。`--skip-style` 跳过 R7-R12/R16-R19，
  **不跳** R21/R22/R23。
- 回归夹具：`cd scripts && python3 -m unittest test_check_wiki_docs -v`（造临时 vault，
  覆盖各规则的红/绿两面与退出码）。改校验器必须同批跑它。
- 段落级引用只有两种锚形态：`[[doc#^块锚]]` 指一段、`[[doc#标题]]` 指一节；没有 `§` 语法。
  正文里要写语法样张（`[[…]]`）必须放围栏或行内代码，否则会被当解析成真链接。
- mermaid 的分工见条款 ⑭：文档面禁止，聊天面随用；渲染与目检是人工动作，不在校验器里。

## 文末允许清单（校验器从这里读，改清单就是改标准）

```text
<!-- wiki-abbrev-allowlist:start -->
# 甲类 · 单位与量纲（读者无需展开）
MB KB GB TB PB DPI PPI FPS PX HZ KHZ MHZ GHZ
# 乙类 · 格式 / 协议 / 平台名（跨领域无歧义）
API URL URI HTTP HTTPS TCP UDP TLS SSH IP DNS JSON JSONL YAML XML HTML CSS JS SVG
PNG JPG JPEG GIF PDF CSV TSV SQL UUID ASCII UTF SHA CDN CI UI UX
# 丙类 · 流程记号（日志级别 / 验收读数 / HTTP 动词）
PASS FAIL WARN ERROR INFO DEBUG EXIT SKIP OK TODO FIXME GET POST PUT PATCH DELETE HEAD
<!-- wiki-abbrev-allowlist:end -->
```

只准这三族；领域缩写与机构缩写（GCR / ICRP / IAEA / CERN / NIST / NIEL…）不得进清单——
把它们塞进允许清单等于删掉条款 ⑧。

```text
<!-- wiki-plainwords:start -->
# 甲类 · 作者点名的词（字面就是反例）
人面子 => 报告开头的卡片（或直接说「结论卡」）
印象 => 结论摘要（或直接说「先看这里」）
# 乙类 · 抽象名词包裹（用动词+名词说清）
抓手 => 具体做法（写清谁做什么）
赋能 => 提供 …（写清提供了什么）
闭环 => 走完一轮（写清从哪回到哪）
颗粒度 => 细到什么程度
叙事 => 写法（或直接说「怎么说」）
心智 => 理解（或直接说「怎么看」）
布道 => 推广
沉淀 => 存下来（写清存成了什么）
对齐 => 改成一致（写清哪两处改成一致）
<!-- wiki-plainwords:end -->
```

## 结构模板（照抄）

````markdown
# <topic>

**总体结论：一句话给答案。** 第二句补范围与前提，≤3 句。

```human
## 结论
<做了什么 + 结果 + 要不要作者决定；≤3 行>

**关键数字**：<改了 N 文件 · M 条断言绿 · 耗时 · 规模，3-7 个>
```

![[assets/<批>/key-chart.png]]

图 1 <图注 = 结论句，≤120 字符>

```human
## 一、<部分名>
**<本节一句话结论>**
```

关键推导、数据、代码锚点与限制直接写在正文（必需的证据不折）。

## 二、<部分名>

**<本节一句话结论>**

本节依据与限制直接展示。

## 附录

<原始过程记录、命令清单、全量清单>
````

要点：卡片是人面（一屏可见），围栏外是机面（完整细节，折进抽屉）；图与图注写在卡体内；
每个 `##` 首行一句加粗结论；正文按「图 N」引图，不写路径。

## 场景包（按调研性质取一个，别自创）

| 包 | 文档角色（`type`） | 进度信号 |
|---|---|---|
| 科研 | `research-log`（逐日条目，链出当日产物）· `problem`（一问题一篇，解决时 `status: solved` 并链证据）· `literature-note`（一论文一篇，**原件 PDF 下载进 `attachments/`**，命名 `firstauthor-year-shorttitle.pdf`，只给远程链接算缺陷）· `conclusion` | `status` 字段 |
| 学习 | `learning-map`（索引即阅读顺序）· 知识点文档（一篇一概念，前置写 `Prerequisites: [[…]]`）· 课件/截图进 `attachments/` | `to-learn`/`learning`/`mastered` |
| 工程 | `adr`（一决一策，`proposed`/`accepted`/`superseded`，被替代链后继）· 实验验证记录（引触发它的 ADR/problem） | `status` |
| 写作 | `manuscript` / `outline` / `source-note`（一源一篇，可授权时原件进 `attachments/`） | — |
| 团队库 | `runbook`（失效标 `superseded` 并链替代）· `faq`（一问一篇）· `onboarding`（阅读路径索引） | `status` |

frontmatter 契约：

```
---
type: research-log      # 上表角色名
status: open            # 已完结用 solved / done / accepted / mastered / published
summary: <读者提要 40–100 字>   # 新文档写这里；旧文的 <!-- reader-summary --> 标记仍被读，但不再新增
---
```

读者提要按字计：汉字一字算一、英文/数字连续串算一，标点空白不计；R21 硬判新文档。

## 不要做

- 别把报告写在 vault 外（聊天里发完，词条全断）。别把答案埋在背景后面，别在每节先讲过程。
- 别在图里写解释（图内标签，图注结论，正文推理）。别把 `attachments/a.png` 当正文文字。
- 别在多篇文档各写一份同名定义。别引用文档（`[[some-doc]]` / `[x](foo.md)`），要么引词条、要么带锚。
- 别用 mermaid 画交付文档的图（条款 ⑭）。别给已被引用的文档改名（同批修好引用方）。
- 别把附件散落在文档旁或 vault 外——vault 会搬走，仓内证据树不会。

## 遗留（已知、本批未动）

- 图片悬空豁免（`wiki-img-exempt`）与词条豁免（`wiki-term-exempt`）的存量迁移归作者决定，校验器只报不动。
- 文档库既有存量文档按「fix what you touch」整改；全库整改用 `--strict-style`。
