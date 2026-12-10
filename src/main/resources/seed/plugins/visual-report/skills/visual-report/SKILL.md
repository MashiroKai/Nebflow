---
name: visual-report
description: 可视化汇报工具：由专业工具渲染 SVG 图表并落盘，交付文本给绝对路径；含人读交付体例（首屏骨架、体量预算）与图源路线。需要出图、架构图、流程图、数据可视化、可视化报告时使用。
---

# Visual Report — 可视化汇报

用专业工具生成可视化内容并落盘交付。展示与打开归 Nebula——节点没有展示面，禁止在交付文本里
指示人类打开路径。共享规范（铁律 / 嵌入路径 / 暗色 / 渲染器 / 自检）见 `skills/core/SKILL.md`，
写作总纲见 `skills/writing-standard/SKILL.md`，**本文只管图表生成层与人读交付体例**。

## 工作流

1. 用 Bash 跑专业工具 → 输出 SVG（交互件出 HTML，视频出 MP4）；
2. 落盘（如 `~/.stand/plots/<topic>.svg`）→ 把绝对路径写进交付文本；
3. 单文档 ≤3 图（硬性，取舍序见 core §1.4），超限降级表格/文字并在首屏声明。

## 图源路线（文档面；mermaid 只留给聊天面）

| 要画的东西 | 工具 | 随包脚本 |
|---|---|---|
| 结构 / 流程 / 架构 / 分层 / 拓扑（彩色区块 + 引线 + 虚线分组容器） | graphviz `dot` | `skills/core/scripts/arch-diagram.py`（JSON→dot→SVG；`--demo` 示例） |
| 数据图（折线/柱/散点/热力图/频谱/等高线/3D 曲面） | matplotlib（+ numpy/scipy/pandas） | 场景 skill 内的 demo 脚本 |
| 电路原理图 | schemdraw | `skills/eda/` |
| 数字时序/波形 | wavedrom | `skills/timing/` |
| 分子 / 反应 | rdkit（3D 交互 3Dmol.js） | `skills/biology/`、`skills/chemistry/` |
| 地图 / 星图 | cartopy / folium / skyfield | `skills/geo-map/`、`skills/astronomy/` |
| 图网络 | networkx + pyvis | `skills/network/` |
| 行情 K 线 | mplfinance | `skills/finance/` |
| 动效 / 交互 3D / 视频 | Remotion · three.js · mpl_anim（全部经 motion-toolkit） | `skills/motion-toolkit/` |

场景对照全表与样张索引见包根 `Plugin.md`。**mermaid 不进交付文档**（作者令 2026-12-05 19:07）：
聊天面可以用它渲给人看，文档面必须换成上表里能真实渲染成文件的那条路线。

## 出图常量（一份，别自拟第二套）

```python
NEUTRAL = '#8a8f98'        # 非强调系列
ACCENT  = '#5e6ad2'        # 强调（sapphire blue）
SEQUENTIAL = ['#e8eaed', '#b8bfd4', '#8893b3', '#586792', '#3a4a75', '#1e2e58']
plt.rcParams.update({'font.size': 12, 'axes.titlesize': 16, 'axes.labelsize': 13,
                     'axes.spines.top': False, 'axes.spines.right': False})
```

- 一张图一个视觉故事：一种强调色突出关键数据，其余退成中性灰；≤5 类分类；禁彩虹色/jet、
  禁每个系列一种色相、禁纯黑纯白当数据色。
- 标题 16–20px、轴标签 13px、刻度 11–12px（等宽数字）；图例放轴外（`bbox_to_anchor=(1,1)`）、
  每条 ≤ 一行、不给图例加标题；≤3 条线时直接在线端标注系列名。
- 只标关键点数值；单位写在轴标签里；figure 8–10 × 4–5 inch；仅水平网格 `alpha=0.3`；
  `plt.tight_layout(pad=1.5)`。
- **图内不写解释**：轴标签、刻度、短图例、最多一个短标注；解释进图注与正文（wiki-docs 条款 ⑪）。

**结构图（graphviz）**：语义色四类（客户端中性灰 / 核心强调蓝 / 存储暖色 / 外部虚线白底）、
同类同形状、`rankdir=LR` 表流程 `TB` 表层级、edge label 只写协议名或数据类型。

```bash
python3 skills/core/scripts/arch-diagram.py --demo --out ~/.stand/plots/arch_example.svg
# 或给一份 JSON（groups 画虚线容器、nodes 带 kind、edges 带 label/style）：
python3 skills/core/scripts/arch-diagram.py --spec arch.json --out ~/.stand/plots/arch.svg
```

## 人读交付体例（节点 result 的一屏摘要与人读件共用）

人读件落 `~/.stand/docs/<域>/`：活文档 `<topic>.md`、阶段件
`<topic>__<YYYYMMDD>_<HHMMSS>[__<chainId>].md`（topic 前置、时间块后置；命名细则见
`skills/wiki-docs/SKILL.md`）。取证件/过程件落 `<ws>/.nebflow/{Spec,evidence,reports,tasks,results,tmp}/`；
写在 `<ws>/.nebflow/**` 下再声明「人读」无效，要给人看必须外移。

**首屏四段骨架（顺序固定）**：

1. `### 结论` —— ≤5 行，**第一句就是结论**（不是背景、不是「本次任务」）。
2. `### 要做什么 / 有什么影响` —— 两栏表；影响回答「要不要你决定」「有什么功能会变」。
3. `### 大白话` —— ≤150 字符、零术语：无反引号、无 `file:line`、无 `n-xxx`/`chain-`、无未翻译英文词。
4. `### 术语对照` —— 每个非日常词一句人话（无则写「无」）。

**体量预算**：首屏 < 8 KB 且 < 80 行；正文（到 `## 附录` 之前）验收 ≤4,000 字符、改 bug·加功能
≤8,000、调研·复盘 ≤12,764、产品设计硬顶 20,300 字符；`## 附录` 之后 ≤ 正文 5× 且要有目录、
不得载唯一结论。超限先砍到上限再交付，长取证进附录。

**交付尾行**：完整件落盘 → result 文本 = 一屏摘要 + 一句「完整交付物：`<绝对路径>`」，禁粘长正文。

**该画必须画**：数值对比/趋势（≥2 组数值，或含 对比/相差/倍数）⇒ 横向条形图；流程/调用链/状态机
（全文箭头 ≥3）或结构/分层/拓扑 ⇒ graphviz；时间线（≥4 事件）⇒ 时间轴。预算与取舍见上文「工作流」3。

## Markdown 书写规则（聊天面与文档面共用）

**① 图与材料嵌入，不给裸路径。** `![信号对比](</abs/path/chart.svg>)`；反例 = 路径文本冒充内容
（`图表见 /abs/path/chart.svg`）。路径/文件清单只能进附录或清单件。内嵌路径须落在 core §2 白名单。

**② 可跳转目录。** 文档含 ≥3 个二级章节或正文 >6,000 字符时，正文开头列锚点目录
（`- [结论](#结论)`）；标题改名时目录同批更新。一屏内能看完的不加。

**③ 公式一律 LaTeX。** 行内 `$p = \frac{n}{N}$`，独立公式单独成段。反例：`E = m*c^2`（上下标丢失）、
公式截图贴 PNG（不可检索）。

**④⑤ 排版、彩色、缩写、平实语言、卡片与骨架**：条款原文、允许清单与正反例都在
`skills/wiki-docs/SKILL.md`（条款 ⑦⑧⑨⑩⑪）；机器面 `check_wiki_docs.py` 的 R7–R12、R16–R23。

## 项目知识库交付（vault）

属于项目知识库的 markdown/HTML（调研、复盘、设计说明）必须写进
`<dataRoot>/projects/<project>/.stand/docs/`（注册目录，不是工作区仓库的 `docs/`），
附件进 `attachments/` 或 `assets/`，vault 相对路径引用；Obsidian 格式、词条、引用纪律按
`skills/wiki-docs/SKILL.md` 执行，交付前跑它的校验器（零新增违规才算交付）。

## HTML 报告

只有「信息本身需要视觉承载」且产物是人读交付件时才出完整 HTML：否则裸 SVG + 文字回复。
HTML 外壳用 core §3 的 CSS 变量（不硬编码 hex、不嵌自定义字体），SVG 内联或自带暗色 media query，
落盘后把绝对路径写进交付文本。样式细则不归本包——本包只保证图与外壳变量对。
