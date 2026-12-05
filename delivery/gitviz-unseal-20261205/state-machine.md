# state machine — 入口可见性与工作树区块（gitviz-unseal-20261205）

## before

```mermaid
stateDiagram-v2
  [*] --> Sealed
  Sealed: GITVIZ_SEALED = true 入口不渲染 零 git-graph 请求
  Sealed --> Sealed: 刷新/重连（projectsView 不落盘 不回该视图）
  Sealed --> Unsealed: 源码改常量（需重建前端产物）
  Unsealed: 卡头钮在 点击进面板
```

## after

```mermaid
stateDiagram-v2
  [*] --> Unsealed
  Unsealed: GITVIZ_SEALED = false 卡头钮在（可访问名 Git 可视化 只读 + 项目名）
  Unsealed --> Panel: 点击卡头钮（卡片翻转）
  Panel: git-viz 视图 ready 泳道+热力+分支清单+工作树区块
  Panel --> List: 返回（返回条 / 手机 tl 角钮）
  List: 项目列表视图
  List --> Panel: 再次点击入口
  Panel --> Unsealed: 回滚（常量改回 true 需重建）
  SealedRef: 封存态 零入口 零请求
  Unsealed --> SealedRef: 一行常量回滚
```

两态之间只有一条受控边（`GITVIZ_SEALED`），无中间态、无落盘视图种类；`projectsView` 不持久化，
因此刷新后一律回到列表（与封存前一致，判据 E4d/M8 钉住）。
