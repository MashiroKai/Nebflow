# 行为：分钟级轮询通道的三条臂与老客户端降级

## Before

账号级数据没有轮询通道：收藏/面板配置只有本机存档，跨机器的搬运不存在；消费面各自拉
整表，没有变更检测（`/api/canvas-favorites` 的 `version` 只在同一引擎内用于乐观闸）。
老引擎与官网之间的兼容问题由官网侧的版本闸补齐（`lib/local-auto-login.ts` 的
`MIN_LOCAL_AUTO_LOGIN_VERSION`），引擎侧没有"不认识就降级"的同步语义。

```mermaid
flowchart LR
  A["设备 A 本机存档"] -->|"无通道"| B["设备 B 本机存档"]
  A -.->|"整表拉取"| U["消费面（每次全量）"]
```

## After

同一条通道按客户端能力分三条臂：新客户端走 `If-None-Match` 变更检测（命中即 `304` 空
体）与增量下发；不论新旧客户端，写面都可上行（幂等键保证重放不重复生效）；老客户端
（不带 `X-Nf-Sync-Cap`）拿到 200 + `sync:false` + 空变更集的降级体，可整包忽略。

```mermaid
flowchart TB
  C["设备引擎（客户端）"] --> Q{"带 X-Nf-Sync-Cap?"}
  Q -->|"是"| E{"If-None-Match 命中当前 etag?"}
  E -->|"命中"| NM["304 · 空响应体 · X-Nf-Next-Poll-Sec=退避值"]
  E -->|"未命中"| D["200 · 仅变了条目（since 之后）+ 新 etag + 新游标"]
  Q -->|"否（老客户端）"| L["200 · sync:false · degrade:local-only · changes:[]"]
  C -->|"PUT 变更集（幂等键）"| W["应用 / 重复 / 落败 / 复活拒绝 / 容量拒绝"]
  W --> V["通知：版本+etag+游标 + stats（清理读数）"]
  NM --> P["按 nextPollSec 定时：60 → 三连空变 300 → 有变更回 60"]
  D --> P
```

| 臂 | 触发 | 结果 | 判据（本批读数） |
|---|---|---|---|
| 变更检测 | `If-None-Match` 命中当前 etag | `304`，响应体 0 字节 | 验收 ② 通过（`bytes == List.empty`） |
| 增量下发 | `since` 游标 | 只有 `seq > since` 的条目，含 `op=delete` 墓碑 | 验收 ③/⑤ 通过 |
| 退避 | 连续 3 次无变更 | `nextPollSec=300`（`X-Nf-Next-Poll-Sec`） | 验收 ④ 读数 `60,60,300,300` |
| 钳位 | `sync.pollSec=5` | 生效值 30 | 验收 ④ 钳位用例通过 |
| 老客户端 | 缺 `X-Nf-Sync-Cap` | 200 + `sync:false` + `degrade:"local-only"` + 空 `changes` | 验收 ⑥ 通过（无 401/403） |
| 幂等 | 同键同 `idem` 重放 | `applied=0, duplicates=1`，版本不变 | 验收 ① 通过 |

## 本批不动的边界（期 3-B 之前的两档暂存）

- 现役 `/api/canvas-favorites`（单机收藏档）本批一行不改：前端切到新面之前，两档并存，
  新面无数据时不影响旧面；切换与一次性导入由期 3-B 决定。
- 面板配置同引擎多端继续走现役 wsHub 帧（`canvasFavoritesChanged` 一族），跨机器腿才是
  本批的轮询通道——不新造第二条推送（设计 §6.6 末条的既有约束）。
- `/api/portal/status` 的 5s 轮询是在线态面，与内容同步无关，不得合并（设计 §6.6 明写）。
