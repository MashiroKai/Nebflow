# visual-report — 插件使用指导（插件包根说明）

> 本文件是包根说明件：装载器**不注入**它，派发选配只看 `plugin.json` 的 description；
> 作业指令在各 `skills/<skill>/SKILL.md`（spawn 时全文注入）。文中路径均相对本包根。

## 这个包能做什么

按场景出图并产出人读报告：拿到任务先判出口（报告？过程记录？），再按 §2 选场景，
动笔前读 `skills/core/SKILL.md`（公共规范）与对应 `skills/<scene>/SKILL.md`（场景增量），
交付前按 `skills/wiki-docs/SKILL.md` 校验（属于项目知识库的文档）。

## 1. 两条硬分工（作者令）

- **图源**：交付文档里的图必须由工具**真实渲染成文件**后嵌入（graphviz / matplotlib /
  schemdraw / wavedrom / rdkit / cartopy …）。**mermaid 只给主会话聊天回复用**，不进文档；
  机器面 = `skills/wiki-docs/scripts/check_wiki_docs.py` 的 R23 `doc-mermaid`。
  结构图（彩色区块 + 引线 + 虚线分组容器）= `python3 skills/core/scripts/arch-diagram.py`。
- **词条走 CLI，本包不提供 MCP 工具**：本包只有 skills、无 `mcp.json`（`stand plugin list`
  的 `mcp:` 列为 `-`），挂载后不会多出工具——这是协议事实。词条能力在
  `tools/stand-terms`（`rebuild|list|show|doc|refs|stats`）、`check_wiki_docs.py --dump-terms`
  与引擎侧 `GET /api/wiki/term`。

## 2. 场景目录（17 场景 + 2 共享模块）

| 场景 | skill（自 `skills/`） | 核心工具 | 交付形态 | 样张（自 `skills/`） |
|---|---|---|---|---|
| academic-research 学术调研 | academic-research/ | pymupdf（两遍法裁图）· graphviz · matplotlib | 论文原图图集（原图为主体，自绘 ≤3） | core/references/demos/academic-research.md |
| tech-architecture 技术架构 | tech-architecture/ | graphviz dot（分层集群） | 架构调研（总览 → 组件 → 数据流 → 取舍） | core/references/demos/tech-architecture.md |
| engineering 工程测试 | engineering/ | matplotlib · numpy/scipy/pandas · graphviz | 工程/性能验证（五节骨架 + 四列判定表） | core/references/demos/engineering.md |
| office 办公 | office/ | matplotlib（≤1 图）· 表格为主 | 周报/汇报 · 会议纪要 | core/references/demos/office.md |
| education 教育讲解 | education/ | matplotlib · graphviz；动效经 motion-toolkit | 讲义/课件（直觉→形式化→图解→练习） | core/references/demos/education.md |
| eda 电路 | eda/ | schemdraw · matplotlib · graphviz | 原理图 → 逐级原理 → 参数表 | core/references/demos/eda.md |
| timing 时序 | timing/ | wavedrom-cli（npx）· matplotlib（降级） | 信号表 → 波形 → 逐段解读 | core/references/demos/timing.md |
| biology 生物分子 | biology/ | rdkit · matplotlib | 结构 → 描述符 → 构象 → 复算 | core/references/demos/biology.md |
| chemistry 化学 | chemistry/ | rdkit · 3Dmol.js | 反应式验证 + 物种网格 + 交互 3D | core/references/demos/chemistry.md |
| architecture 建筑空间 | architecture/ | matplotlib patches · three.js（经 motion-toolkit） | 米制平面 → 轴测 → 交互体块 | core/references/demos/architecture.md |
| mathematics 数学 | mathematics/ | matplotlib + mpl_anim · manim | 过程动画 + 误差定量 | core/references/demos/mathematics.md |
| art 艺术色彩 | art/ | p5.js（库按需取）· matplotlib | 生成艺术 + 色彩分析（种子/参数可复现） | core/references/demos/art.md |
| music 音乐 | music/ | numpy/scipy · matplotlib · tone.js | 频谱/卷帘/语谱 + 可听化 | core/references/demos/music.md |
| geo-map 地理 | geo-map/ | cartopy · folium | choropleth 静态图 + 交互地图 | core/references/demos/geo-map.md |
| astronomy 天文 | astronomy/ | skyfield · matplotlib | 星图 + 天象数值表（禁手算降级） | core/references/demos/astronomy.md |
| finance 金融行情 | finance/ | mplfinance · pandas | K 线主图 + 辅助图（模拟数据双声明） | core/references/demos/finance.md |
| network 图网络 | network/ | networkx · pyvis · matplotlib | 静态布局 + 结构度量 + 交互探索 | core/references/demos/network.md |
| **motion-toolkit**（共享模块） | motion-toolkit/ | Remotion · three.js · mpl_anim | 动效唯一环境说明与渲染封装（引用不复制） | core/references/demos/education-motion.md |
| **wiki-docs**（文档纪律） | wiki-docs/ | check_wiki_docs.py（Python 3 标准库） | vault 契约：Obsidian 格式 / 词条 / 校验器 R1–R23 | — |

## 3. 决策树

1. **出口判定**：人读报告按 `skills/writing-standard/SKILL.md`；纯机器记录不进套件。
2. **按内容形态选场景**（拿不准取报告主体形态；并存时选承载结论的那类）：讲义/概念 → education；
   文献调研 → academic-research；架构/组件/数据流 → tech-architecture；时序波形 → timing；电路 → eda；
   办公件 → office；工程实验 → engineering；分子 → biology/chemistry；函数/收敛/几何 → mathematics；
   建筑 → architecture；生成艺术/色彩 → art；音频 → music；地图 → geo-map；星历 → astronomy；
   图网络 → network；K 线 → finance。
3. **动效/交互附加层**：一律经 `skills/motion-toolkit/SKILL.md`（引用不复制），降级链以其 §4/§5 为准。
4. **动笔前 cross-check**：读对应 `skills/core/references/demos/<scene>.md` 对齐体例与图预算。

`physics-sim` 不单独立场景：物理仿真的可见产物只有过程动画（motion-toolkit）与交互 3D
（education 动效层），数值与收敛曲线归 mathematics。

## 4. 共享动效模块（motion-toolkit）

三栈集中一处：Remotion（React → 本机 Chrome → MP4）、three.js（npm 本地化 → 自包含交互 HTML）、
mpl_anim（matplotlib → MP4/GIF）。被 education（动效层）、mathematics（出片）、architecture
（体块交互）引用；其余场景需要动效时同样只引用不复制。降级链：Remotion 失败 ⇒ mpl_anim + 
imageio-ffmpeg ⇒ PillowWriter GIF ⇒ 静态多帧 PNG；three.js 失败 ⇒ `--cdn` 版 ⇒ matplotlib 静态分步图。

## 5. 安装、启用与验证

- **安装/分发**：Nebflow seed 官方分发，随实例 seed 自动下发；装载为「在位即生效」。
- **停用**：面板「封禁该插件」/ `POST /api/plugins/visual-report/revoke`。
- **内容变更**：包内任何字节改动都漂移 digest，面板标「内容已变更」（可见性提示，不拦截装载）；
  发布方按语义版本递增 `plugin.json` 的 `version`。显示名（含空格）只能写在 `description` 与
  本文件的标题里——协议没有 display name 字段。
- **验证**：`stand plugin list` 看版本/技能面/`mcp:` 列；`tools/stand-plugins mounts --project <p>`
  看项目分配面；工具是否就绪用最小命令自检（`dot -V`、`python3 -c "import matplotlib"`），
  缺装按 `skills/core/SKILL.md` §5 降级。

## 6. 维护约定

- **新增场景**：`skills/<scene>/SKILL.md` + 样张 `skills/core/references/demos/<scene>.md` →
  补本节 §2 表与 §3 决策树。
- **新增工具**：先过 `skills/core/SKILL.md` §6 自检模板（检测 + 降级），再同步场景 SKILL。
- **本文件定位**：按需 Read 面；SKILL.md 是注入面权威，两者不一致以 SKILL.md 为准并回改本文。
