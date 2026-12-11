---
name: writing-standard
description: 可视化报告跨场景统一写作与渲染验收标准。
---
# 可视化报告写作总纲

本标准适用于 visual-report 的所有人读报告；各场景只补自身差异，不得降低此标准。独立消息、工具协议与纯机器日志不属于报告。

1. 文首先给结论、关键依据及限制；一段一个论点。表格用于精确对照，不能替代全部说明。
2. 结论、关键依据、反证、限制和风险必须在正文直接可见，不得折叠。仅不影响理解的超长原始日志等过程记录可折叠，正文先总结其相关事实。
3. 每份报告至少一张有意义的图；有数据分解至少两张，第二张必须表达不同的可靠关系。数据分解文档在正文写 `<!-- data-breakdown -->`，以启用机检的两图计数；例如耗时分段报告须声明，普通无分解报告不声明。没有可靠第二关系时停手，向作者请求裁定；禁止造数、占位或自行免图。
4. 时间和耗时分解用柱状或瀑布图；数量分布用条形图；状态、流程或依赖用流程图；前后比较用对比图。注明来源、单位、范围与口径，区分估算与实测，不将并行窗口相加。
5. 每张图包括模板和示例都必须使用目标阅读面同版本渲染器实际渲染验证；渲染失败等于无图。记录版本、命令及结果，检查标签、数值、遮挡。依赖不可用时停止交付并说明，不能用语法存在或 SVG 字节数代替视觉检查。
6. 遵守 core 的上限与可访问性；需超过图预算且无法保留结论载体时拆文档。
7. **术语、英文全拼、「图件四要素」与人话速记表硬规范（2.0.3 升级）**：正文、图表标题与结论中严禁裸写未经解释的英文缩写或黑话，**每个英文缩写首次出现必须按「中文名（完整英文全拼，缩写）」标注完整英文全拼与一句话含义**并双链指向集中术语词条；每张插图下方必须配齐**「图件四要素」**说明——① **图意**（横纵轴物理量、单位与仿真基准前提）；② **逐曲线/图例条件解码（强制项）**：凡图例中出现的每一条曲线、每一组柱状条、每一个内部方案代号或简写（如 `Scheme A/B`、`V0 shell`、`V2+DOI`、`P0/P1`、`D0/D1/S0/S1`、`p/e-/n`、`gamma FP`、`n eff`、`HG/LG`、`ISO` 等），必须在图下方紧邻的「图例与曲线条件解码」中逐条一一对应写成完整中文人话（明确：几何/材料方案 + 粒子类型 + 触发/算法/门槛条件），严禁未解释的内部代号、未展开实验分组编号或裸英文简写；③ **整体趋势**；④ **拐点/峰谷原因**。**「一句话人话翻译 + 对比速记表」硬要求（2.0.3 新增）**：凡是多子图、多指标或多方案对比图，图下说明**必须附带一张「一句话人话翻译 + 对比速记表」**（含：子图/指标名、一句话大白话翻译、各曲线/方案的直观对比表现）——用接地气的大白话一句点透物理直觉，不端着、不掉书袋。标准示范表如下：

| 子图 | 指标名称 | 一句话翻译 | 中子（反冲质子 · 蓝线） | $\gamma$（康普顿电子 · 红线） |
|---|---|---|---|---|
| (a) | 局部最大 $dE/dx$ | 最狠那一脚踩多重 | 高（向右拖长尾） | 低（挤在 ~0.2 MeVee/mm） |
| (b) | 全局 $E_{\text{sum}}/L_{\text{MST}}$ | 全程平均有多浓 | 高（整体右移） | 低（偏左集中） |
| (c) | 3D PCA 线性度 | 脚印走得直不直 | 极直（紧聚近 1.0） | 较弯/分散（向左拖尾） |
| (d) | TDC 表观速度 $\beta_{\text{app}}$ | 两点间是不是光速 | 慢（远低于 1） | 近光速（在 $\beta_{\text{app}}\approx 1$） |

## 完整上下文和读者提要

报告交代是什么、为什么、怎么做及前因后果。缺陷报告必须说明导致的问题、修复方式和修复后的实测结果；尚未验证须直说，不能把计划当结果。

正例：`/Users/kaiyu/.stand/projects/stand/.stand/docs/startup-duration-breakdown__20261117_124628.md` 的结论指出 19.634 秒窗口和不可归因的限制，并明确还没有独占计时与对照。反例：同文以表格代替图，需要读者自行比较五段窗口（原文第 9 行明确声明免图）；不能凭此把混合窗口当作项目挂载独占耗时。

每份文档需要 40–100 字读者提要，说明主题、目标读者及结论；汉字每个计一，英文及数字连续单词各计一，标点和空白不计。用文档语言、直接平实的语气，不重复标题，不加署名、时间、工作流元数据，也不用“本文档”套话。位置待作者裁定：暂支持 frontmatter `summary:` 或正文 `<!-- reader-summary -->` 后的非空段。它是面向读者的内容提要，与禁止正文流程元数据的规则暂按并存理解，须请作者确认。

词条库对接契约（尚未接线）：重建时按统一提要抽取函数读取并校验 40–100 字；键采用项目标识加 vault 相对路径，一文一条，重命名视为键变更；词条卡先展示提要，卡内图标再打开原文。索引源为 vault，校验失败显式报告并不纳入合格条目；是否保留旧索引须另批裁定。

## 场景分册目录

- 项目知识库路径与引用：`../wiki-docs/SKILL.md`
- 通用图形工具与人读交付：`../visual-report/SKILL.md`
- 公共图形规范：`../core/SKILL.md`
- 周报与会议：`../office/SKILL.md`
- 性能、实验：`../engineering/SKILL.md`
- 架构与流程：`../tech-architecture/SKILL.md`
- 其他场景：查包根 `Plugin.md` 的场景目录。

## 可复制的 Mermaid 渲染验证示例

准备本机与目标阅读面相同版本的 Mermaid 浏览器包及 Playwright；路径由调用方提供，不依赖特定仓库路径。以下脚本验证**聊天回复面**的 Mermaid 块（交付文档已改由工具渲染，见 wiki-docs R23）；输出逐图结果及传入的版本，失败返回非零。还须人工核查渲染图的可读性。

```javascript
// node verify-mermaid.cjs <文档.md> <mermaid.min.js> <版本号>
const fs = require('fs');
const { chromium } = require('playwright');
(async () => {
  const [doc, vendor, version] = process.argv.slice(2);
  if (!doc || !vendor || !version) throw Error('需要文档、渲染器和版本');
  const blocks = [...fs.readFileSync(doc, 'utf8').matchAll(/```mermaid\s*\n([\s\S]*?)```/g)].map(m => m[1]);
  if (!blocks.length) throw Error('没有 Mermaid 图');
  const browser = await chromium.launch({headless: true});
  try {
    const page = await browser.newPage();
    await page.setContent('<html><body></body></html>');
    await page.addScriptTag({path: vendor});
    const results = await page.evaluate(async blocks => {
      mermaid.initialize({startOnLoad:false, securityLevel:'strict', flowchart:{htmlLabels:false}});
      const results = [];
      for (let i=0; i<blocks.length; i++) {
        try { const r = await mermaid.render('figure'+i, blocks[i]); results.push({index:i+1, ok:r.svg.includes('<svg')}); }
        catch (e) { results.push({index:i+1, ok:false, error:String(e)}); }
      }
      return results;
    }, blocks);
    console.log(JSON.stringify({version, results}));
    if (results.some(r => !r.ok)) process.exitCode = 1;
  } finally { await browser.close(); }
})().catch(e => { console.error(e); process.exitCode = 1; });
```
