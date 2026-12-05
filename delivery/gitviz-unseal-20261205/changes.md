# changes — gitviz 面板解封 + 工作树只读区块（gitviz-unseal-20261205）

## what

1. **解封**：`src/main/resources/web/js/featureFlags.js` 的 `GITVIZ_SEALED` 由 `true` 改 `false`
   （一行，作者 2026-12-05 11:51 令「git 面板 / worktree 可以打开」），并补 `@type {boolean}`
   注解（避免字面量 `false` 让 `gitvizSealed()` 的 `=== true` 被判为无重叠比较 TS2367）。
   入口本体 `projectTab.js` 的 `.project-gitviz-btn[data-gitviz-project]` 与点击腿**原样保留**，
   只由该开关条件渲染 ⇒ 回滚仍是一行。
2. **工作树只读区块**（前端）：`gitVizView.js` 新增 `renderWorktrees()` + 工作树详情分支；
   `gitViz.css` 新增 `.gitviz-wt-*` 样式。区块形态 = 每行一个仓库副本（分支或 detached 短 sha /
   路径 / 干净与否「干净·有未提交改动·未探·路径已失效」/「跳转」），跳转 = 面板内定位到该分支
   泳道（分支不在图窗内则定位到该工作树详情）。只读：零写请求。
3. **数据面**（后端，additive）：`src/main/scala/nebflow/core/project/GitGraph.scala` 在
   `git-graph` 载荷里新增 `worktrees` 块——`git worktree list --porcelain` +
   逐个 `git status --porcelain`（`dirty` 口径与 `scripts/stand-wt.py:is_worktree_dirty` 一致；
   探不到 = `null` 不猜），`total` 报全量、`items` 只给前 10 行（`MaxWorktreeRows`）。
   只读子命令白名单由 5 条扩到 7 条（`worktree` / `status`，两条都不写工作区）。
   `tools/gitviz-dev/git-graph.mjs`（契约参考实现）同步同形实现，避免第二份契约漂移。
4. **两处 UI 缺陷修复**（解封后首屏实测暴露，均已取证）：
   - 四角钮在桌面档 0×0（`.g2-fab` 只给材质、几何只在手机媒体块里）⇒ 缩放/热力图与
     分支问答两条腿在桌面上等于不可点；补 `--ds-hit-row` 桌面基准档（44×44，命中自身）。
   - 提交行固定 24px 节距内文本可换行 ⇒ 多 ref 行压字；改单行收起（`.gitviz-subject` /
     `.gitviz-ref-chip`），两条 CSS 截断违例按既有台账机制登记
     （`scripts/noclip-floating-baseline.json`，severity=exempt，owner=本批）。
5. **判据文件**：`tests/gitviz-seal.spec.mjs` → `tests/gitviz-entry.spec.mjs`（git mv，重写为
   「封存态零入口 / 开通态入口+面板+工作树区块」双向判据；封存腿用副本树翻常量，产品零改动）。

## why

面板与数据面自 2026-11-21 起被封存（整面板零入口），代码/i18n/CSS/后端工具面一行未删，
作者看不见的原因只有那一行常量。同时「worktree」在本仓此前只有 CLI（`scripts/stand-wt.py`
的 12 个子命令）与 delegate 链座，**没有**任何前端入口 ⇒ 本批按「最小只读区块 + 一键跳转」
补一块，不新造第二套面板。

## impact

- 产品面：项目卡卡头新增一个入口钮（每卡一枚，24×24 命中盒）；面板内右侧新增一个只读区块
  （至多 10 行 + 全量计数）。封存回滚 = 常量改回 `true`（入口与区块随之不渲染）。
- 数据面：`GET /api/projects/<name>/git-graph` 载荷新增 `worktrees` 键（additive）；
  每次请求最多多 10 次 `git status`（实测 0.05–0.2s/次，Windows 本仓）。
- 兼容性：旧后端（无 `worktrees` 键）时前端整块不渲染、不报错 ⇒ 前后端可分开上线。
- 生效条件：dev 树刷新即见；打包态需 `node scripts/build-web.mjs` + `sbt assembly` 重建并
  重启宿主（在役实例 beta.4 不重建就看不到）。
- 边界：`PANEL_HIDE_WORKSPACE_SECTIONS`（工作区折叠块）未动，两个开关各自独立（判据 E1c/E4d 钉住）。
