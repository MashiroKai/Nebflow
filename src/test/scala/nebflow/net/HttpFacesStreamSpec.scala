package nebflow.net

import cats.effect.IO
import cats.effect.std.Dispatcher
import cats.effect.unsafe.implicits.global
import munit.FunSuite

import java.net.http.HttpClient
import java.net.{InetSocketAddress, ProxySelector}
import java.net.URI

import scala.concurrent.duration.*

/**
 * sttp 流式构造面（阶段 2 收编批，2026-12-02）与 sharedToolsSync 策略的层内钉定：
 *
 *   - `sttpStream` 构造注入面：version 钉 HTTP/1.1（LLM 腿 D1）、connectTimeout
 *     读数、**每调用新建**（per-attempt 独立 abort 原语的构造前提，非 memoized）、
 *     dispatcher 透传（fs2 backend 在场）；
 *   - 代理面翻谱：`Selector` 挂装腿装配好的选择器（LLM 直连批装配产物）、
 *     `JdkDefault` 不调 `.proxy`（选择器缺席 = 改前 `withProviderProxy` 的 None 形态）、
 *     `JdkDefaultSelector` 显式绑定 `ProxySelector.getDefault()`（SharedBackend P1
 *     显式钉定形态）；
 *   - `sharedToolsSync` 策略读数：version=None（JDK 缺省 h2 偏好——改前无
 *     `.version()` 调用）+ NORMAL 重定向 + 10s + 显式 getDefault 绑定，与
 *     `nebflow/shared` 的 SharedBackend 构造参数逐字一致；
 *   - `sttpSync(sharedToolsSync)` memoized 单例：LLM 腿三个消费点共享同一 backend
 *     （原 SharedBackend.instance 单例语义承接）。
 *
 * 全部 introspection 读数与内存对象：零外部网络、零真实拨号。
 */
class HttpFacesStreamSpec extends FunSuite:

  private def withDispatcher[A](k: Dispatcher[IO] => A): A =
    Dispatcher.parallel[IO].allocated.flatMap { case (d, release) => IO(k(d)).guarantee(release) }.unsafeRunSync()

  // ── sttpStream 构造注入面 ─────────────────────────────────────────────────

  test("sttpStream: h1 pin + connectTimeout readout + fresh client per call + backend present") {
    withDispatcher { d =>
      val before = HttpFaces.constructedClients
      val g1 = HttpFaces.sttpStream(HttpFaces.SttpStreamRequest("llm-shared", 30.seconds, dispatcher = d))
      val g2 = HttpFaces.sttpStream(HttpFaces.SttpStreamRequest("llm-shared", 30.seconds, dispatcher = d))
      assertEquals(g1.client.version(), HttpClient.Version.HTTP_1_1, "D1: h1 pinned on every construction")
      assertEquals(g1.client.connectTimeout().get().toMillis, 30000L)
      assert(g1.client ne g2.client, "sttpStream must NOT memoize — per-attempt needs a fresh client")
      assert(HttpFaces.constructedClients - before >= 2L, "each sttpStream call builds one client")
      assert(g1.backend != null, "fs2 stream backend must be present (dispatcher passed through)")
    }
  }

  test("sttpStream: connectTimeout is taken from the request each call (live Defaults read semantic)") {
    withDispatcher { d =>
      val g = HttpFaces.sttpStream(HttpFaces.SttpStreamRequest("llm-attempt", 7.seconds, dispatcher = d))
      assertEquals(g.client.connectTimeout().get().toMillis, 7000L)
    }
  }

  // ── 代理面翻谱 ────────────────────────────────────────────────────────────

  test("sttpStream: Selector face attaches the leg-assembled selector") {
    withDispatcher { d =>
      val legSelector = ProxySelector.of(InetSocketAddress("127.0.0.1", 7897))
      val g = HttpFaces.sttpStream(
        HttpFaces.SttpStreamRequest("llm-shared", 30.seconds, HttpProxyFace.Selector(legSelector), dispatcher = d)
      )
      val selected = g.client.proxy().get.select(URI.create("https://sub.lrical.com/v1"))
      assertEquals(selected.size(), 1)
      assertEquals(selected.get(0).address(), InetSocketAddress("127.0.0.1", 7897))
    }
  }

  test("sttpStream: JdkDefault face leaves the builder default selector (absent-selector form)") {
    withDispatcher { d =>
      val g = HttpFaces.sttpStream(HttpFaces.SttpStreamRequest("llm-shared", 30.seconds, dispatcher = d))
      assert(g.client.proxy().isEmpty, "JdkDefault = no .proxy call (withProviderProxy None form)")
    }
  }

  test("JdkDefaultSelector face binds ProxySelector.getDefault explicitly (SharedBackend P1 form)") {
    val expected = ProxySelector.getDefault()
    val c = HttpFaces.httpClient(HttpFaces.sharedToolsSync)
    assert(c.proxy().isPresent, "explicit binding must be present")
    assert(c.proxy().get eq expected, "bound selector must be the JVM default captured at build time")
  }

  // ── sharedToolsSync 策略读数（SharedBackend 构造参数逐字承接） ─────────────

  test("sharedToolsSync: version=None + NORMAL redirects + 10s + explicit default binding") {
    val c = HttpFaces.httpClient(HttpFaces.sharedToolsSync)
    assertEquals(c.version(), HttpClient.Version.HTTP_2, "no .version() call ⇒ JDK default h2 preference")
    assertEquals(c.connectTimeout().get().getSeconds, 10L)
    assertEquals(c.followRedirects(), HttpClient.Redirect.NORMAL)
    assert(c.proxy().isPresent)
  }

  test("sttpSync(sharedToolsSync) is memoized: three leg consumption points share one backend") {
    val b1 = HttpFaces.sttpSync(HttpFaces.sharedToolsSync)
    val b2 = HttpFaces.sttpSync(HttpFaces.sharedToolsSync)
    assert(b1 eq b2, "SharedBackend.instance singleton semantic carried by memoization")
  }

end HttpFacesStreamSpec
