# screenshots — gitviz 面板解封 + 工作树只读区块（gitviz-unseal-20261205）

viewports
: 1440×900（桌面，浅色档 + 深色档）、390×844（手机视口，手机层项目页）。

scenario
: 项目视图 → 项目卡卡头「Git 可视化」钮（解封后可见可点）→ 点击进入只读次级面板 →
  泳道图渲染 → 四角控件（桌面：右下问答；手机：四角齐备且 tr/bl/tl 真响应）→
  右侧「工作树（只读）」区块（分支 / 干净与否 / 跳转）。封存态对照见 before.png。

fixture or command
: `node tests/gitviz-entry.spec.mjs`（装置 = `scripts/lib/visual-harness.mjs`，
  数据面 = `tools/gitviz-dev/git-graph.mjs` 对本仓的真实只读读数；取证目录由
  `GITVIZ_ENTRY_EVIDENCE_DIR` 指定）。判据编号与逐条读数见同目录 `changes.md`。

## before.png — 封存态（常量翻回 true 的副本树）

项目卡卡头**没有** Git 可视化钮，`/git-graph` 零请求，卡片其余部分照常。
（副本树 = 源树拷贝 + 一行常量改回 `true`，产品源码零改动。）

## entry.png — 解封后项目视图入口（1440×900 浅色）

每张项目卡卡头出现「Git 可视化（只读）」入口钮（卡名右侧、取消加载钮左侧）。

## after.png — 面板打开 + 泳道图 + 工作树区块（1440×900 浅色）

点击入口 ⇒ 卡片翻转进 git-viz 视图：贡献热力图、4 条泳道（19 边 / 20 节点）、
分支清单、以及本批新增的「工作树（只读）：10/73 个仓库副本」区块（每行 = 分支 /
路径 / 干净与否 / 跳转）。

## after-dark.png — 深色档（1440×900）

同上，`--card-bg` 走暗档 token（rgba(30,34,45,.88)），泳道边 19、工作树行 10。

## entry-mobile-390x844.png / after-mobile-390x844.png / worktrees-mobile-390x844.png

手机视口 390×844：卡头入口可见可点（24×24 命中盒）→ 面板可开、泳道 19 边、
四角 48×48 齐备、工作树区块 10 行，页面无横向溢出（scrollWidth − clientWidth = 0）。
