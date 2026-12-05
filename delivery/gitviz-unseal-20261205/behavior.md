# behavior — gitviz 面板解封 + 工作树只读区块（gitviz-unseal-20261205）

## before

- `GITVIZ_SEALED = true` ⇒ `projectCardHtml()` 的条件渲染把卡头钮摘掉 ⇒ 项目视图产品面
  **零入口**；`openGitViz()` 仅能由代码调用，`/git-graph` 在产品路径上零请求。
- 面板内没有工作树读数面；worktree 只有 CLI（`scripts/stand-wt.py`）与 delegate 链座。
- 面板桌面档四角钮 0×0（几何只在手机媒体块），提交行可换行、与相邻行压字。

## after

```mermaid
flowchart TD
  A[项目视图 项目卡卡头] -->|点击 Git 可视化 只读| B[git-viz 次级面板]
  B --> C[贡献热力图 + 泳道图]
  B --> D[分支清单 / 选中项详情]
  B --> E[工作树 只读 区块]
  E -->|跳转| D
  E -->|分支在图窗内| F[该分支泳道高亮 + 详情切到该分支]
  E -->|分支不在图窗内| G[详情切到该工作树 路径/分支/状态]
  C -.数据面.-> H[GET /api/projects/name/git-graph]
  H --> I[git log/for-each-ref/rev-list/merge-base]
  H --> J[git worktree list --porcelain]
  H --> K[git status --porcelain 仅前 10 个工作树]
```

- 封存回滚（before 的等价面）仍是一行：`GITVIZ_SEALED = true` ⇒ 钮不渲染、点击腿无宿主、
  零 `/git-graph` 请求；面板代码与工作树区块代码全部保留（判据 E6 钉住）。
- 旧后端缺 `worktrees` 键时，前端整块不渲染（不占位、不报错）⇒ 前端可先上、后端随重建生效。
