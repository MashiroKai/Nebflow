package nebflow.gateway.infra

import nebflow.gateway.*
import nebflow.shared.LlmProtocol

/**
 * settings-panel-jev-imagegen 批 B 件（2026-10-28）spec——每模型连接性测试探针
 * 的纯函数面 + 有界等待 + 脱敏纪律 + 真实 HTTP 一击（本地 stub，127.0.0.1 随机
 * 端口）：
 *  1. 端点/请求体/鉴权头按协议面（镜像两适配器的拼装形态）；
 *  2. 2xx = 可用（带延迟读数）；provider 错误体 = 失败（错误摘要可诊断）；
 *  3. 🔴 脱敏：key 值的任何出现都被抹成 `***`（错误面/预览面都过 sanitize）；
 *  4. 有界诊断超时（20s 档，挂起端点 1s 内不可证——本 spec 用挂起 stub 钉
 *     「失败而非永久转圈」的形态，等待上限读数不逐毫秒钉）。
 */
class ProviderModelProbeSpec extends munit.FunSuite:

  // ── 1. 纯函数面 ──────────────────────────────────────────────

  test("endpointFor: anthropic 拼 /v1/messages，openai 拼 /chat/completions，尾斜杠归一") {
    assertEquals(
      ProviderModelProbe.endpointFor(LlmProtocol.Anthropic, "https://api.commandcode.ai/provider/"),
      "https://api.commandcode.ai/provider/v1/messages"
    )
    assertEquals(
      ProviderModelProbe.endpointFor(LlmProtocol.OpenAI, "https://api.commandcode.ai/provider/v1/"),
      "https://api.commandcode.ai/provider/v1/chat/completions"
    )
    // 已带路径尾的 base 原样保留（适配器同款防双拼）。
    assertEquals(
      ProviderModelProbe.endpointFor(LlmProtocol.OpenAI, "https://x.ai/v1/chat/completions"),
      "https://x.ai/v1/chat/completions"
    )
  }

  test("requestBody: 1 token 最小调用，两协议同形，零凭据位") {
    for proto <- List(LlmProtocol.Anthropic, LlmProtocol.OpenAI) do
      val body = ProviderModelProbe.requestBody(proto, "some/model").noSpaces
      assert(body.contains("\"max_tokens\":1"), "最小调用 1 token（几十 token 级真实配额）")
      assert(body.contains("some/model"))
      assert(!body.toLowerCase.contains("bearer") && !body.contains("x-api-key"), "body 永不携带凭据材料")
  }

  test("authHeaders: anthropic=x-api-key+version，openai=Bearer") {
    val a = ProviderModelProbe.authHeaders(LlmProtocol.Anthropic, "k1")
    assertEquals(a.contains("x-api-key" -> "k1"), true)
    assertEquals(a.exists(_._1 == "anthropic-version"), true)
    assertEquals(ProviderModelProbe.authHeaders(LlmProtocol.OpenAI, "k2"), List("Authorization" -> "Bearer k2"))
  }

  test("sanitize: key 值出现处一律 *** （空 key = identity）") {
    assertEquals(ProviderModelProbe.sanitize("Bearer sk-abc dead", "sk-abc"), "Bearer *** dead")
    assertEquals(ProviderModelProbe.sanitize("no secret here", "sk-abc"), "no secret here")
    assertEquals(ProviderModelProbe.sanitize("untouched", ""), "untouched")
    assertEquals(ProviderModelProbe.sanitize("untouched", "   "), "untouched")
  }

  // ── 2+3+4. 真实 HTTP 一击（本地 stub）────────────────────────

  private def withStub[A](handler: com.sun.net.httpserver.HttpExchange => Unit)(f: String => A): A =
    val server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext(
      "/",
      (exchange) =>
        handler(exchange); exchange.close()
    )
    server.start()
    try f(s"http://127.0.0.1:${server.getAddress.getPort}")
    finally server.stop(0)

  test("call: 2xx 正体 = Ok（延迟读数 + 预览脱敏）") {
    withStub({ ex =>
      val b = "{\"ok\":true}".getBytes
      ex.sendResponseHeaders(200, b.length)
      ex.getResponseBody.write(b)
    }) { base =>
      ProviderModelProbe.call(LlmProtocol.OpenAI, base, "sk-live-999", "m1") match
        case ProviderModelProbe.Verdict.Ok(latency, reply) =>
          assert(latency >= 0)
          assertEquals(reply, "{\"ok\":true}")
        case other => fail(s"expected Ok, got $other")
    }
  }

  test("call: 2xx 错误壳 = Failed（zhipu 200-carrier 先例同判）；4xx = Failed 带可诊断摘要") {
    withStub({ ex =>
      val b = "{\"error\":{\"message\":\"model not found\"}}"
      ex.sendResponseHeaders(200, b.getBytes.length)
      ex.getResponseBody.write(b.getBytes)
    }) { base =>
      ProviderModelProbe.call(LlmProtocol.OpenAI, base, "k", "m") match
        case ProviderModelProbe.Verdict.Failed(detail) =>
          assert(detail.contains("model not found"), s"2xx 错误壳必须当失败并带 provider 消息: $detail")
        case ProviderModelProbe.Verdict.Ok(_, _) => fail("200-carrier error must not read as Ok")
    }
    withStub({ ex =>
      val b = "{\"error\":{\"message\":\"deepseek/deepseek-v4.1-flash is not supported on this endpoint\"}}"
      ex.sendResponseHeaders(400, b.getBytes.length)
      ex.getResponseBody.write(b.getBytes)
    }) { base =>
      ProviderModelProbe.call(LlmProtocol.Anthropic, base, "k", "m") match
        case ProviderModelProbe.Verdict.Failed(detail) =>
          assert(detail.startsWith("HTTP 400"), s"4xx 失败带状态码: $detail")
          assert(detail.contains("not supported"), "provider 自述错误进摘要（可诊断显示位的数据源）")
        case ProviderModelProbe.Verdict.Ok(_, _) => fail("400 must not read as Ok")
    }
  }

  test("call: 🔴 脱敏——响应体回显 key 值时，错误面与预览面都只剩 ***") {
    withStub({ ex =>
      val b = "{\"error\":{\"message\":\"bad key sk-live-999 for model m\"}}"
      ex.sendResponseHeaders(401, b.getBytes.length)
      ex.getResponseBody.write(b.getBytes)
    }) { base =>
      ProviderModelProbe.call(LlmProtocol.OpenAI, base, "sk-live-999", "m") match
        case ProviderModelProbe.Verdict.Failed(detail) =>
          assert(!detail.contains("sk-live-999"), s"错误面泄漏 key: $detail")
          assert(detail.contains("***"), "key 值出现处一律 ***")
        case ProviderModelProbe.Verdict.Ok(_, reply) =>
          assert(!reply.contains("sk-live-999"), "预览面泄漏 key")
    }
  }

  test("call: 传输层失败 = Failed（连接拒绝可诊断，非静默）") {
    // 随机空闲端口上的死端点：连接拒绝（Windows/mac 同形归 Failed）。
    val socket = new java.net.ServerSocket(0)
    val deadPort = socket.getLocalPort
    socket.close()
    ProviderModelProbe.call(LlmProtocol.OpenAI, s"http://127.0.0.1:$deadPort", "k", "m") match
      case ProviderModelProbe.Verdict.Failed(detail) => assert(detail.nonEmpty)
      case ProviderModelProbe.Verdict.Ok(_, _) => fail("dead endpoint must not read as Ok")
  }

  // ── 失败阶段可证性（作者令 2026-11-29 18:45：错误原因显示不清楚）────────────
  // 作者报障：连接类失败只给裸异常文本，读不出「请求根本没送达」这一可证阶段。

  test("🔴 transport failure carries explicit stage: connection refused states request never reached upstream") {
    val socket = new java.net.ServerSocket(0)
    val deadPort = socket.getLocalPort
    socket.close()
    ProviderModelProbe.call(LlmProtocol.OpenAI, s"http://127.0.0.1:$deadPort", "k", "m") match
      case ProviderModelProbe.Verdict.Failed(detail) =>
        assert(detail.contains("连接失败") || detail.contains("请求未送达"), s"连接失败必须写明阶段（请求未送达上游），旧文本无法归因: $detail")
        assert(!detail.toLowerCase.contains("timeout"), s"连接失败不得写成超时: $detail")
      case ProviderModelProbe.Verdict.Ok(_, _) => fail("dead endpoint must not read as Ok")
  }

  test("transportStage: 类型化阶段判定（连接拒绝/DNS/TLS/TCP超时）；未知类型 = None 不编造") {
    assert(
      ProviderModelProbe.transportStage(new java.net.ConnectException("Connection refused")).exists(_.contains("连接失败")),
      "ConnectException → 连接失败（请求未送达上游）"
    )
    assert(
      ProviderModelProbe.transportStage(new java.net.UnknownHostException("nope.invalid")).exists(_.contains("DNS")),
      "UnknownHostException → 域名解析失败"
    )
    assert(
      ProviderModelProbe.transportStage(new javax.net.ssl.SSLHandshakeException("bad cert")).exists(_.contains("TLS")),
      "SSLException → TLS 握手失败"
    )
    assert(
      ProviderModelProbe
        .transportStage(new java.net.SocketTimeoutException("read timed out"))
        .exists(_.contains("TCP")),
      "SocketTimeoutException → 连接后等待超时（TCP 层）"
    )
    assertEquals(ProviderModelProbe.transportStage(new RuntimeException("weird")), None, "无类型化证据不编造阶段")
  }

  // ── 诊断等待上限（作者令 2026-11-29 18:45）─────────────────────────────────
  // 🔴 等待耗尽只证「诊断等满了自身上限、期间无任何响应」，不得写成模型请求超时；
  //    文案单点 = nebflow.shared.DiagnosisWait（要求句式 + 机判令牌）。

  test("🔴 diagnosis wait exhaustion writes the bounded-cap fact, NOT a model-request timeout") {
    // 挂起 stub + 显式短等待上限（spec 缝；生产恒走 4 参入口与 20s 预算，预算不变）。
    withStub(_ => java.util.concurrent.locks.LockSupport.parkNanos(3_000_000_000L)) { base =>
      ProviderModelProbe.call(LlmProtocol.OpenAI, base, "k", "m", timeoutMs = 400L) match
        case ProviderModelProbe.Verdict.Failed(detail) =>
          assert(detail.contains("诊断等待超过"), s"必须写明诊断等待上限事实: $detail")
          assert(detail.contains("尚未确认模型请求失败原因"), s"必须承认失败原因未确认: $detail")
          assert(detail.contains("bounded-diagnosis-wait"), s"机判令牌在位: $detail")
          assert(!detail.contains("(bounded diagnosis wait)"), s"旧歧义文案必须退场: $detail")
        case ProviderModelProbe.Verdict.Ok(_, _) => fail("hanging endpoint must not read as Ok")
    }
  }

  test("transportDetail: 消息在 cause 链上时不丢（JDK 常把消息留在 cause）") {
    val wrapped = new RuntimeException(new java.net.ConnectException("Connection refused: no further information"))
    val detail = ProviderModelProbe.transportDetail(wrapped)
    assert(detail.contains("连接失败"), s"阶段前缀在位: $detail")
    assert(detail.contains("Connection refused"), s"cause 链消息带上: $detail")
  }
end ProviderModelProbeSpec
