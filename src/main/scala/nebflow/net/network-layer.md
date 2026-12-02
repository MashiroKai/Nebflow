# 统一出站网络层规范（nebflow/net）

> 所有出站连接客户端的构造点必须取道 `src/main/scala/nebflow/net/`；自阶段 4 起豁免清单恒为空，新代码零豁免。

## 1. 层的面与策略字段

| 模块 | 职责面 | 关键类型 / 策略字段 |
|---|---|---|
| `NetLayer.scala` | 生命周期与策略装配宿主 | `stream(StreamPolicy)`（`legs`、`Route.Direct` / `ProxyOnly` / `Auto(Fallback)`）、`events: ConnectionEventLog`、`legFacts`、`selfCheck: NetLayerSelfCheck`（`portListening` / `healthzOk`） |
| `HttpFaces.scala` | HTTP / WS / sttp 构造面 | `HttpPolicy(name, connectTimeout, proxyFace, version, followRedirects)`、`HttpProxyFace`（`Bypass` / `JdkDefault` / `Selector` / `JdkDefaultSelector` / `Explicit`）、`UrlConnRequest(url, connectTimeout, readTimeout, proxyFace)`、`WsConnectRequest`、`SttpStreamRequest`；提供 `httpClient` / `sttpSync`（按策略 memoized）与 `sttpStream` / `freshClient` / `dialClient` / `bareClient` / `wsConnect` / `wsBuilderOn` / `urlConnection` / `sttpSyncBare`（按需新建） |
| `SocketFaces.scala` | 裸套接字 / TLS 构造面 | `DialRequest(host, port, connectTimeoutMs, soTimeoutMs, face)`、`dial` / `startTls` / `channelConnect` / `connectedSocket` / `dialJudged` |
| `LarkFaces.scala` | 飞书 SDK 构造面 | `restClient` / `wsClient` / `WsHandle` |
| `ProxyResolver.scala` | 系统代理解析 | 仅 `ProxyEnable=1` 且 `ProxyServer` 在场时可用；`AutoConfigURL`（PAC）在场如实上报不可判定、备腿不可用；TTL 30s |
| `NetLayerDiagnostics.scala` | 诊断读数渲染 | `conn-diag` 三类行（策略腿表 `LegFact`、P2P 负缓存 `NegcacheFact`、最近回退事件 `isFallbackRow`） |

## 2. 什么必须经层（构造面 vs 消费面）

1. **构造面必须经层**：以下形态的语法与符号构造只允许出现在 `src/main/scala/nebflow/net/`：
   - JDK `HttpClient.newBuilder` / `HttpClient.newHttpClient` / `.newWebSocketBuilder`
   - sttp backend 构造：`HttpClientSyncBackend` / `HttpClientFs2Backend` / `Fs2HttpClientBackend` / `DefaultSyncBackend`
   - `URL.openConnection` / `URL.openStream`
   - 裸套接字：`new Socket(...)` / `SocketChannel.open` / `AsynchronousSocketChannel.open` / `SSLSocketFactory` / `createSocket` / `DatagramSocket` / `DatagramChannel`
   - 飞书 SDK 连接客户端：`WsClient.Builder` / `com.lark.oapi.ws.Client` / `LarkClient.newBuilder` / `com.lark.oapi.Client.newBuilder`
2. **存量腿的消费面留在腿侧**：`send`、流式读取、业务重试、协议读写（IMAP/SMTP/WS 帧）保留在各业务腿；不强改现有消费面语义。
3. **新代码优先用层的高层面**：新代码在行为中性时优先使用 `NetLayer.stream` 与 `HttpFaces.httpClient` / `sttpSync` / `sttpStream` 等统一面，避免新增独立重连/回退状态机。

## 3. 超时、代理与观测规则

- **超时显式化**：构造连接必须通过策略对象显式声明 `connectTimeout`（或 `UrlConnRequest` / `DialRequest` 超时）；LLM 补全（含 `AnthropicAdapter` 非流式与流式、`OpenAiAdapter`）统一显式设置 `.readTimeout(Defaults.LlmReadTimeoutSec.seconds)`（600s），避免落入 sttp 60s 隐式缺省。
- **代理语义不可被悄悄抹平**：P2P / LAN / 本机回环必须显式使用 `HttpProxyFace.Bypass` 或 `UrlProxyFace.NoProxy`；禁止把禁代理腿改为系统代理。
- **观测词汇统一**：回退状态机切换与恢复事件必须复用阶段 0b 词汇写入 `ConnectionEventLog`（`down/proxy-failover`、`up/direct-restored` 含 `direct-success` 与 `cooldown-elapsed`、`retry/proxy-failover`）；`selfCheck` 探活不进 `HealthMonitor` 台账。

## 4. 静态闸、AST 拦截与例外管理

- **正则闸**：`scripts/check-outbound-net.mjs`（已接入 `npm run check:static` / `scripts/run-checks.mjs`）扫描 `src/main/scala`，豁免清单 `scripts/check-outbound-net.exemptions.json` **恒为空（`entries: []`）**，阶段 4 起禁止新增任何豁免。
- **Scala AST / 符号级拦截**：`.scalafix.conf` 启用 `Disable` 规则（已接入 `sbt "scalafix --check"` / CI），在语义符号层拦截上述 JDK / sttp 连接构造；仅 `src/main/scala/nebflow/net/` 内对应实现文件通过 `// scalafix:off Disable` 显式划界。
- **包分层例外**：跨包反向边仅在 `scripts/layer-exemptions.json` 具名登记并附退役条件，遵循只减不增原则（`SharedBackend.instance` 退役后 `shared -> net` 已随同删条）。
- **前端边界**：`src/main/resources/web/js/` 外链请求受 `StaticRoutes` CSP `connect-src`（`'self' http://127.0.0.1:* http://localhost:*` 及显式 CDN）约束，新增外部域请求须同步评估 CSP。
