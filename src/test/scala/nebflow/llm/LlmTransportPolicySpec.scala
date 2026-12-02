package nebflow.llm

import munit.FunSuite

import nebflow.net.HttpProxyFace

import java.net.{InetSocketAddress, ProxySelector}

/**
 * LLM 腿的代理面装配承接钉定（阶段 2 收编批，2026-12-02）。
 *
 * 构造点进层后（HttpFaces.sttpStream），腿 companion 只剩装配期读数映射：
 * `providerProxySelector` 在场 ⇒ `Selector` 挂装（LLM 直连批选择器）；缺席 ⇒
 * `JdkDefault`（不调 `.proxy`，builder 缺省选择器——改前 `withProviderProxy` None
 * 形态的零行为变化承接）。本 spec 钉死两态映射与构造期读取语义（读 var 当前值，
 * 不缓存——per-attempt 每请求读的语义承接）。
 *
 * 全内存对象：零网络、零构造。
 */
class LlmTransportPolicySpec extends FunSuite:

  test("providerProxyFace: absent selector ⇒ JdkDefault (builder default selector form)") {
    val prev = LlmInterface.providerProxySelector
    try
      LlmInterface.providerProxySelector = None
      assertEquals(LlmInterface.providerProxyFace, HttpProxyFace.JdkDefault)
    finally LlmInterface.providerProxySelector = prev
  }

  test("providerProxyFace: present selector ⇒ Selector face carrying the same instance") {
    val prev = LlmInterface.providerProxySelector
    try
      val sel = ProxySelector.of(InetSocketAddress("127.0.0.1", 7897))
      LlmInterface.providerProxySelector = Some(sel)
      LlmInterface.providerProxyFace match
        case HttpProxyFace.Selector(carried) => assert(carried eq sel, "must carry the assembled selector instance")
        case other                           => fail(s"expected Selector face, got $other")
      // 构造期读取：var 换装后下一次读数跟着变（不缓存）。
      val sel2 = ProxySelector.of(InetSocketAddress("127.0.0.1", 7898))
      LlmInterface.providerProxySelector = Some(sel2)
      LlmInterface.providerProxyFace match
        case HttpProxyFace.Selector(carried) => assert(carried eq sel2)
        case other                           => fail(s"expected Selector face after re-assembly, got $other")
    finally LlmInterface.providerProxySelector = prev
  }

end LlmTransportPolicySpec
