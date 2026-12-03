# NebLink REST NetLayer 直连优先故障转移设计

## 目标与边界

NebLink REST 请求统一通过 `nebflow.net.HttpFaces` 管理直连与代理备用腿。默认直连优先，复用既有代理解析通道：`nebflow.neblink.relay.proxyUrl`、HTTPS/HTTP_PROXY 与 Windows 系统代理；不新加代理凭据配置。代理用 JDK HTTP CONNECT，TLS 证书和主机名仍由 JVM 默认校验。令牌只写入 NebLink 请求的 Authorization 头，不进入诊断或切换日志。

## 策略与重试

有可用代理时直连连接阶段预算 2 秒，整次请求共享 10 秒 deadline；无代理时保持旧 15 秒建连预算。直连连续失败 2 次启用 5 分钟冷却，冷却期每次请求先探测直连，成功立即切回，失败则使用备用腿。备用腿连续失败 2 次熔断 5 分钟。只在 `HttpConnectTimeoutException` / `ConnectException` 的建连失败时切备用；连接建立后，只有 GET/HEAD 等幂等请求可在剩余总预算内重试一次；普通 POST/PUT/DELETE 不自动重放。仓内幂等键虽用于附件/登出专用路径，但通用 REST 入口未提供键标记，因此暂不将带键写请求纳入自动重试。

## 观测与安全

NetLayer 既有 `LegFact` 增加 REST 当前腿、备用腿地址类型、失败计数及最近切换原因；状态 API 加法字段 `restNetwork` 显示 `direct` / `proxy`。结构化切换日志记录腿、connect/send 阶段、异常类型、耗时、是否换腿和原因；不记录 URL 查询、Authorization、代理认证材料。

## 行为对照与验证

| 改前 | 改后 |
|---|---|
| 固定 Bypass，连接失败返回错误 | 直连优先；建连失败且有备用时按预算转代理 |
| 无请求级腿状态 | NetLayer 诊断与 NebLink status 显示当前腿/代理状态 |
| 任意异常直接失败 | 仅幂等请求允许发送后有限重试；非幂等写不重放 |

代理认证不在本期范围；当前 V7EUCHT 本地代理无认证，需认证的代理暂不支持。下一个发布版安装后，在 V7EUCHT 搜索好友一次：成功时 `/api/neblink/status` 的 `restNetwork.leg` 为 `direct` 或 `proxy`；直连故障转移应见 `[net-layer] channel=neblink-link-client leg=direct phase=connect ... switched=true reason=direct-connect-failure`，恢复时应见 `switched=direct reason=probe-recovered`。不贴令牌或代理凭据。
