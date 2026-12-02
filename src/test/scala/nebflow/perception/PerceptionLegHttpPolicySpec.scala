package nebflow.perception

import munit.FunSuite

import java.net.http.HttpClient

import nebflow.net.HttpFaces

/**
 * perception 两腿的构造注入面钉定（阶段 3 第二批收编批，2026-12-02）：
 *
 * 改前腿内 `HttpClient.newBuilder.version(HTTP_1_1).connectTimeout(3s).build()`
 * （无 `.proxy()`）⇒ 收编后经 [[HttpFaces.httpClient]] 注入，策略属性搬
 * companion。本 spec 用 introspection 读数钉死注入产物与改前构造逐字一致、
 * 两腿策略不共享（各自一只 client——改前两腿本就各持一只）。
 */
class PerceptionLegHttpPolicySpec extends FunSuite:

  test("engine-leg policy readings: HTTP/1.1 + 3s connectTimeout + JdkDefault (no .proxy)") {
    val c = HttpFaces.httpClient(PerceptionEngineLeg.httpPolicy)
    assertEquals(c.version(), HttpClient.Version.HTTP_1_1)
    assertEquals(c.connectTimeout().get().getSeconds, 3L)
    assert(c.proxy().isEmpty, "JdkDefault = no .proxy() call — verbatim pre-migration shape")
  }

  test("client policy readings: HTTP/1.1 + 3s connectTimeout + JdkDefault; legs never share") {
    val c = HttpFaces.httpClient(PerceptionClient.httpPolicy)
    assertEquals(c.version(), HttpClient.Version.HTTP_1_1)
    assertEquals(c.connectTimeout().get().getSeconds, 3L)
    assert(c.proxy().isEmpty)
    val engineLeg = HttpFaces.httpClient(PerceptionEngineLeg.httpPolicy)
    assert(!(c.eq(engineLeg)), "two legs = two policies = two clients (pre-migration shape: each leg held its own)")
  }

end PerceptionLegHttpPolicySpec
