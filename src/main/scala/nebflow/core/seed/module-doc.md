# core / seed

> 模块向导（自动生成 2026-11-06；职责为人工定稿，文件说明取各自头注首句）。

## 功能

冷启动最小种子集。

**入口建议**：先读 [`SeedService.scala`](SeedService.scala)（本模块最大文件）。

## 文件（1）

| 文件 | 说明 |
|---|---|
| [`SeedService.scala`](SeedService.scala) | SeedService —— 冷启动播种引擎（cold-start seed batch 2026-09-07 设计定稿实现）。 载体 = A：种子资源打包进 jar（`src/main/resources/seed/` |

## 依赖的兄弟模块

[`core/`](../module-doc.md)、[`core/plugin/`](../plugin/module-doc.md)、[`core/project/`](../project/module-doc.md)、[`shared/`](../../shared/module-doc.md)

## 内置插件（seed）单一事实源纪律

- **发布就是最新**：内置插件的任何改动一律直接修改仓内 `src/main/resources/seed/plugins/<name>/`；本地数据根（`<dataRoot>/plugins/<name>/`）仅是运行面镜像，禁止只在本地数据根迭代而不回流进仓。发布打包（`sbt assembly`）将 `src/main/resources/seed/` 打入 jar，保证分发载体与仓内一致；`SeedService` 在启动期对全部在位内置 seed 包执行 digest 仲裁刷新（同时严格保留「用户编辑 > 种子」保护语义）。
- **自研插件不进 seed**：本地自研包（`via=local` / 独立仓库维护的包）严禁收编进 `src/main/resources/seed/plugins/` 或 `seed/manifest.json`（由 `SeedManifestCoverageSpec` K9-d 机械守卫）。
