---
name: core
description: 全场景公共规范（图源路线 / 铁律 / 嵌入路径 / 暗色 / 渲染器兼容 / 自检模板）；所有场景动笔前必读。
---

# visual-report · core — 全场景公共规范

各场景 `skills/<scene>/SKILL.md` 只写场景增量，通用规则一律引用本文，禁止复制漂移。

## 1. 铁律（违反即返工）

1. **图只由工具生成（禁止手画）**：matplotlib / graphviz(dot) / schemdraw / wavedrom / plotly /
   rdkit / cartopy / three.js 等真实渲染出 SVG/PNG 后落盘。禁手写 `<path>`/`<rect>` 拼图、
   禁文本框+箭头伪画、禁 ASCII 画图、禁猜坐标。工具缺装走 §5 降级，不空转。
2. **交付文档里禁止用 mermaid 作图**（作者令 2026-12-05 19:07）：mermaid 只属于**主会话聊天回复**
   （聊天面渲成 SVG）；**子智能体交付的文档**（vault 文档、报告）里的图必须走上面这些工具。
   结构 / 流程 / 架构 / 分层 / 拓扑（彩色区块 + 引线 + 虚线分组容器）的标准路线 =
   `graphviz dot`，随包脚本 `scripts/arch-diagram.py`（`--spec plan.json --out x.svg`，`--demo` 自带三层示例）。
   机器面 = `skills/wiki-docs/scripts/check_wiki_docs.py` 的 R23 `doc-mermaid`。
3. **数值逐字红线**：图内与正文数值与数据源逐字一致——不四舍五入、不写「约」、不脑补缺失值、
   不改单位与口径；来源（实测/拟合/引用）跟数走。
4. **单文档 ≤3 图（硬性）**：命中类别 n≤3 全画；n>3 只画权重前 3（结论依赖的数据关系 >
   时间线 > 流程/调用链 > 三方对比 > 结构/分层），其余降级表格/文字并在首屏加一行「图预算超限」
   声明。被省略类别是结论唯一载体 ⇒ 拆文档。
5. **语言跟随用户**：图内标题/轴标签/图例/注释与交付正文同语言，不混用。
6. **展示权归 Nebula**：节点只落盘 + 在交付文本写绝对路径；禁止指示人类打开路径，禁止调用 Pop。

## 2. 图片嵌入路径

两条面不要混：

- **交付文本 / 卡片里的嵌图**（聊天面渲染）：一律 `~/...` 绝对路径，且必须落在可服务面白名单内
  —— 与引擎侧 `FileRefs.DataRootServedNamespaces`、`NfFilePolicy.NfDataRootAllowlist` 同一张清单：

| 落位 | 说明 |
|---|---|
| `~/.stand/plots/**` | 出图默认位（数据根随实例走：隔离实例换根时前缀随之替换） |
| `<ws>/.nebflow/evidence*/**` | 工作区证据树（目录名 `.nebflow` 是历史事实，不随数据根改名） |
| `~/.stand/{projects,uploads,workspace-items,voice-models}/**` | 项目 / 上传 / 工作项 / 语音模型 |
| `~/.stand/docs/**` | 只放人读件文档本体（图归 `plots/` 或证据树） |

- 路径含空格或中文时整体用 `<...>` 包裹：`![图](~/<带 空格 目录>/a.svg)`。
- 大图集（>20 张）：正文只嵌决策相关子集（`cmp-*` 对照拼图、`adj-*` 逐项配对），全量清单进附录。
- **vault 知识文档里的图**是另一个渲染面：vault 内文件 + vault 相对路径（wiki-docs 条款 ⑥）。
  一件产物两用：出图落白名单 → 同批拷进 vault → 文档引用 vault 内副本。

## 3. 暗色与卡片嵌入

HTML 卡片外壳只用这一份变量表（暗色跟随系统）：

```css
:root { --color-bg:#ffffff; --color-card:#ffffff; --color-text:#1b1e26;
        --color-muted:#8a8f98; --color-accent:#5e6ad2; --color-border:#e8eaed; }
@media (prefers-color-scheme: dark) {
  :root { --color-bg:#14161c; --color-card:#1b1e26; --color-text:#e8eaed;
          --color-muted:#8a8f98; --color-accent:#a0a8e8; --color-border:#2a2e38; }
}
body { background: var(--color-bg); color: var(--color-text); }
```

- SVG 内容层：线条/文字优先 `currentColor` 或内嵌 `<style>` + CSS 变量；独立 SVG 被 `<img>` 引用时
  必须内嵌 `@media (prefers-color-scheme: dark)`；深色底填充可硬编码，文字/线条对比度亮暗两主题
  都 ≥4.5:1。matplotlib 用调色板常量（中性灰 `#8a8f98`、强调 `#5e6ad2`），禁纯黑/纯白当数据色。
- 卡片：SVG 内联嵌（继承卡片变量）；`<img>` 嵌 SVG 时 SVG 自带暗色 media query；PNG/JPG 无主题
  适配——透明底或亮/暗双份。Pop 只挂静态图源（SVG/PNG 的 `~/...`），不放交互与脚本。
- **交付前目检（强制）**：亮主题 → 暗主题 → 关键区域放大，三步各过一遍；交互/动效件按
  「状态 × 主题」截图矩阵逐张看，不许只看首屏；渲染器 stderr 与控制台错误计数必须为 0；
  每张图逐张人读（数值与源逐字、语义正确、无空图/截断/标签互压）。

## 4. 渲染器兼容（本部署 marked v12 实测事实）

1. `##` 后必须带空格（`## 标题`），`##标题` 不识别为标题。
2. GFM 表格分隔行列数必须等于表头列数，否则整表渲染失败。
3. 数学只用 `$...$`（行内）与单独成段的 `$...$`；不用 `$$...$$` / `\(...\)`。
4. `breaks: true`：**段落之间必须空一行**，单换行是强制换行而不是分段。
5. 缩进只认 `&emsp;&emsp;`：两个半角空格被 HTML 折叠吃掉，四个半角空格把该行变成代码块
   （`<pre><code>`）；`&emsp;` 在 Obsidian 与 marked 两面都成立。层级不靠缩进表达，
   要分层就写平级列表 + 表（或加粗前缀）。
6. 彩色只认三个语义色、一篇 ≤4 处：蓝 `#5e6ad2` 结论/判定、红 `#d0342c` 风险/警告、
   绿 `#12874a` 已验证/通过；一般强调用加粗，单处着色 ≤120 字符。
7. 缩写首现给全称或挂词条（`银河宇宙线（GCR）` / `[[GCR]]（全称）`）；允许清单与禁用词表住在
   `skills/wiki-docs/SKILL.md` 的标记块里，本文不复制。
8. 人读写作统一要求见 `skills/writing-standard/SKILL.md`：结论及关键依据、限制正文直给，不得折叠；
   图须经目标阅读面同版本渲染器实际验证。条款原文、正反例与机器面（R7–R23）全在
   `skills/wiki-docs/SKILL.md` 与 `skills/wiki-docs/scripts/check_wiki_docs.py`，本节只写渲染器事实。

## 5. 缺装降级总则

- 优先级：换已有工具 > 纯文本降级；禁止因缺工具空转。
- 常用替换：结构/流程图缺 graphviz ⇒ 换已装工具出的图，或文字层级清单（`├─` / `└─`）；
  时序缺 wavedrom ⇒ matplotlib 阶梯线或文本时序表；电路缺 schemdraw ⇒ 文字网表/引脚表。
  **任何降级都不许手画 SVG，也不许退回 mermaid 交差（文档面）。**
- Python 包只装进 viz 环境（缺省 `python3 -m pip install <pkg>`；网络慢加
  `-i https://pypi.tuna.tsinghua.edu.cn/simple`），不动系统 Python、不重复装已有包。
- node 系工具经 `npx -y <pkg>` 直调，无需全局安装。

## 6. 工具自检模板（每个场景动笔前逐条实测）

> 禁止凭记忆填「已装」。逐工具跑检测命令记读数；缺装按 §5 降级。

| 工具 | 用途 | 检测命令（本机实测） | 缺装降级 |
|---|---|---|---|
| graphviz (dot) | 结构/流程/架构图 | `dot -V`（不在 PATH 时 `where dot` / `--dot-bin` 指定） | 换图源或文字层级清单 |
| matplotlib | 数据图 | `python3 -c "import matplotlib; print(matplotlib.__version__)"` | plotly → 纯表格 |
| mermaid-cli | **仅聊天面** | `npx -y @mermaid-js/mermaid-cli --version` | 不用于文档面 |

工具在位 ≠ 交付合格：交付前按 §3 目检，场景 skill 的自检小节只写本场景增量。
