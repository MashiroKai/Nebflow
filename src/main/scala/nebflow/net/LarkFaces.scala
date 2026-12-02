package nebflow.net

/**
 * 飞书 Lark SDK 出站构造面（统一出站网络层 · 阶段 3 第二批收编，2026-12-02）。
 *
 * 出站闸（`scripts/check-outbound-net.mjs`）的落位点：`WsClient.Builder` /
 * `com.lark.oapi.ws.Client` / `LarkClient.newBuilder` / `com.lark.oapi.Client.newBuilder`
 * 的语法命中只许出现在 `nebflow/net/` 层内（SDK 持有连接的构造点；请求体 builder
 * 如 `CreateMessageReq.newBuilder` 不是连接，闸不匹配）。本面承载组二两腿：
 *   - `social/FeishuChannel.sendText / sendInteractive` 与
 *     `social/outbound/RichFeishuAdapter.client` 的 REST 客户端（每调用新建）；
 *   - `social/FeishuChannel.Listener.start` 的 WS 长连客户端（每连接新建）。
 *
 * 口径（裁定②同款「只收构造点」）：builder 链的参数（appId/appSecret/baseUrl/
 * eventHandler/autoReconnect）由腿逐字透传；**消费面留腿**——REST 的
 * `im().v1().message().create(req)` 调用链、WS 的 `start()/awaitReady/close`
 * 生命周期与失败折返全在腿。零 memoize（改前三处 REST 每调用新建、WS 每连接
 * 新建——SDK 自持连接池/重连，共享会改资源语义）。SDK 类型在此露出：[[WsHandle]]
 * 类型别名供腿侧字段声明（腿内零 `com.lark.oapi.ws.Client` 字面——import 行也算
 * 命中，见闸「保守面」注释）。
 */
object LarkFaces:

  /**
   * `com.lark.oapi.ws.Client` 的层内类型别名——腿侧字段/局部量声明用它，
   * 不在腿内写 SDK ws 客户端 FQN（闸对 `com.lark.oapi.ws.Client` 的保守匹配
   * 含 import 行；类型引用也判命中，只有本层可写）。
   */
  type WsHandle = com.lark.oapi.ws.Client

  /**
   * 飞书 REST 客户端单一构造点（`com.lark.oapi.Client.newBuilder(appId, appSecret)
   * .openBaseUrl(baseUrl).build()` 逐字——sendText/sendInteractive/RichFeishuAdapter
   * 三处改前同链同参）。[[baseUrl]] 用 SDK 的 `BaseUrlEnum`（FeiShu/LarkSuite，
   * FeishuChannel.baseUrlFor 的产物）原样透传。每调用新建，零 memoize。
   */
  def restClient(
    appId: String,
    appSecret: String,
    baseUrl: com.lark.oapi.core.enums.BaseUrlEnum
  ): com.lark.oapi.Client =
    com.lark.oapi.Client.newBuilder(appId, appSecret).openBaseUrl(baseUrl).build()

  /**
   * 飞书 WS 长连客户端单一构造点（`new com.lark.oapi.ws.Client.Builder(appId, appSecret)
   * .eventHandler(handler).domain(domain).autoReconnect(autoReconnect).build()`
   * 逐字——Listener.start 改前同链同参；eventHandler 是腿装配的
   * `EventDispatcher`（回调对与 P2 handler 都在腿），start/awaitReady/close
   * 生命周期留在腿）。每连接新建，零 memoize。
   */
  def wsClient(
    appId: String,
    appSecret: String,
    eventHandler: com.lark.oapi.event.EventDispatcher,
    domain: String,
    autoReconnect: Boolean
  ): WsHandle =
    new com.lark.oapi.ws.Client.Builder(appId, appSecret)
      .eventHandler(eventHandler)
      .domain(domain)
      .autoReconnect(autoReconnect)
      .build()

end LarkFaces
