package nebflow.net

import munit.FunSuite

/**
 * 飞书 Lark SDK 出站构造面（阶段 3 第二批收编批，2026-12-02）的层内钉定：
 *
 *   - [[LarkFaces.restClient]]：`Client.newBuilder(appId, appSecret).openBaseUrl(...)
     * .build()` 逐字——每调用新建、参数透传（base 读数经 SDK 内部状态，断言到实例
 *     面为止）；
 *   - [[LarkFaces.wsClient]]：`new WsClient.Builder(...).eventHandler(...).domain(...)
 *     .autoReconnect(...).build()` 逐字——每连接新建、[[LarkFaces.WsHandle]] 别名
 *     即 `com.lark.oapi.ws.Client`（腿侧零 FQN）。
 *
 * 全部内存构造：零网络（SDK builder build() 只装配配置，不拨号；start 才连——
 * 消费面在腿，本 spec 不触）。
 */
class LarkFacesSpec extends FunSuite:

  test("restClient: per-call new; BaseUrlEnum passthrough; no memoization") {
    val c1 = LarkFaces.restClient("spec-app", "spec-secret", com.lark.oapi.core.enums.BaseUrlEnum.FeiShu)
    val c2 = LarkFaces.restClient("spec-app", "spec-secret", com.lark.oapi.core.enums.BaseUrlEnum.FeiShu)
    assert(c1 != null, "rest client must be constructed")
    assert(!(c1.eq(c2)), "REST client is per-call new (sendText/sendInteractive/RichFeishuAdapter shape)")
    val lark = LarkFaces.restClient("spec-app", "spec-secret", com.lark.oapi.core.enums.BaseUrlEnum.LarkSuite)
    assert(lark != null && !(lark.eq(c1)), "different base url = different instance, same face")
  }

  test("wsClient: per-call new; WsHandle alias is the SDK ws client; handler/domain passthrough") {
    // 空 callback 对合法（长连形态——FeishuChannel 类注：缺省凭据对即长连原形）。
    def dispatcher = new com.lark.oapi.event.EventDispatcher.Builder("", "").build()
    val h1 = LarkFaces.wsClient("spec-app", "spec-secret", dispatcher, "https://open.feishu.cn", true)
    val h2 = LarkFaces.wsClient("spec-app", "spec-secret", dispatcher, "https://open.feishu.cn", true)
    assert(h1 != null, "ws client must be constructed")
    assert(h1.isInstanceOf[com.lark.oapi.ws.Client], "WsHandle must alias com.lark.oapi.ws.Client")
    assert(!(h1.eq(h2)), "ws client is per-connection new (Listener.start shape)")
  }

end LarkFacesSpec
