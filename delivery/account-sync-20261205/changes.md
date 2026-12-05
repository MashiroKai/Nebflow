# 账号级同步写面与分钟级轮询接口（去主机化 · 期 3-A）

## What

新增 `/api/account/sync` 读/写面与 `/api/account/sync/history` 历史面：三族账号级条目
（`favorites` 收藏 / `secrets` 密钥密文条目 / `panel` 面板配置）的增量下发、幂等上行、
墓碑与 90 天保留期、末写胜冲突合并与双版本历史，以及服务端给值的分钟级轮询节奏
（`sync.pollSec` 缺省 60、钳位 30、连续 3 次无变更退避 300s、有变更回 60s）。
存储复用现役账号层（账号根下原子 JSON，0600），不引入第二个数据库引擎。

## Why

设计稿把账号级数据（收藏/密钥/面板配置）定为跨设备同步，作者 2026-12-05 14:51 裁定
「分钟级」并给了全部落地参数。期 3-B 的前端改动需要一个**服务端权威**的契约：变更集
格式、etag/版本生成规则、幂等键、冲突返回码、老客户端降级语义都必须先钉死，否则前端
只能自己发明退避表与冲突策略，两端会漂移。本批正是这块地基。

## Impact

- 前端（期 3-B）只消费：`GET /api/account/sync`（带 `If-None-Match`、`since`、
  `family`）与 `PUT /api/account/sync`，并按响应里的 `nextPollSec` 定时；不自己实现
  退避、不整表重拉。
- 老客户端：不带 `X-Nf-Sync-Cap` 的请求得到 200 + `sync:false` + `degrade:"local-only"`
  的空变更集，可整包忽略，不报错不阻塞（无 401 裸错）。
- 密钥面：只上行密文封套与 `kekVersion`/KDF 参数；KEK 永不出现（服务端白名单丢弃并在
  `stripped` 点名）。
- 现役 `/api/canvas-favorites` 单机面本批不动（前端切换属期 3-B）；两档暂存期间的边界在
  `behavior.md` 里写明。

## Before / After

| 面 | Before | After |
|---|---|---|
| 账号级数据的跨设备通道 | 不存在；收藏/面板只有本机存档，密钥只在本机 `secrets/` | `/api/account/sync` 增量通道 + 幂等上行 + 墓碑 |
| 变更检测 | 无（消费面各自拉整表） | `If-None-Match`/`version` + `304` 空体，禁整表重传 |
| 删除语义 | 各自实现 | 墓碑参与同步、90 天保留、超期退役仍压复活 |
| 冲突 | 无定义 | `updatedAt`→`deviceId`→`idem` 全序确定，双版本进 `history` |
| 轮询节奏 | 无 | `sync.pollSec`（60/钳位 30）+ 三连空变 300s + 回落到 60 |
| 老客户端 | — | 200 降级「只本地」，不 401、不阻塞 |
