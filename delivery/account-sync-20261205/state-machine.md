# 条目状态机：从活条目到墓碑、退役与冲突历史

## Before

本批之前账号级数据没有跨设备状态机：收藏是 `canvas-favorites.json` 的整表替换（版本号
+1，删除即从表里消失，不留痕），密钥是 `secrets/` 目录里的明文文件，面板配置是
`canvas_tabs.json` 的"权威存档 + 墓碑 + 后写赢"但只在本引擎 wsHub 内收敛。三者共同的
缺口是：**删除不留可下发的痕迹**，所以离线设备重连后无法判断"中心删了"还是"本地多了"。

```mermaid
stateDiagram-v2
  [*] --> Live: 本机写入（整表替换）
  Live --> Gone: 删除（表里直接消失，无痕）
  Gone --> Live: 旧副本重新上行（复活，判据缺失）
```

## After

同一条目现在有确定的状态机：活条目、墓碑（保留期内参与下发并压住复活）、退役（保留期
外只留删除水位，仍压住复活）、以及冲突落败版本的 `history` 旁路。任何一态的寻址都用同
一个复合键 `族:归一化自然名`，所以墓碑能精确压住同键的旧副本。

```mermaid
stateDiagram-v2
  [*] --> Live: applied（upsert，rev+1）
  Live --> Tombstone: applied（op=delete，deletedAt>=本地updatedAt）
  Live --> Live: conflict-lost（落败版本进 history，主线不变）
  Tombstone --> Tombstone: 保留期内参与增量下发，压住同键复活
  Tombstone --> Retired: 90 天到期退役（丢 payload 与 history，保留键与 deletedAt）
  Retired --> Retired: 仍拒绝 updatedAt<=deletedAt 的复活
  Retired --> Live: 仅当 updatedAt 严格大于 deletedAt（真正的后写）
  Live --> Live: duplicate（同键同幂等键重放，零状态变化）
```

| 转移 | 判据 | 对端可见后果 |
|---|---|---|
| 活 → 墓碑 | `op=delete`，`deletedAt` 取上行值（缺省 = `updatedAt`） | 增量里出现 `op=delete`，对端删除本地副本 |
| 活 → 活（落败） | 全序 (`updatedAt`,`deviceId`,`idem`) 小于主线 | 主线不变，落败版本进 `history` 可查 |
| 墓碑 → 退役 | `now - deletedAt >= 90 天` | 不再带 payload/history，`retired:true`，仍压复活 |
| 退役 → 活 | `updatedAt > deletedAt`（严格大于） | 真后写才允许复活 |
| 任何 → duplicate | 同键 + 同 `deviceId` + 同 `idem` | 零状态变化：版本/etag 不动，轮询不抖 |
