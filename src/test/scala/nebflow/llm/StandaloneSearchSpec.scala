package nebflow.llm

import cats.effect.{IO, Ref}
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.shared.*

import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.duration.*

/**
 * WebSearch P2 (2026-08-25, docs/Nebflow/20260825_websearch-fetch-optimization.md
 * §Phase 2): 搜索与模型额度解耦 — Tier 2a standalone search API. The core
 * acceptance P2-1 (standalone search works while the model pipeline is dead,
 * zero LlmHandle sends) is exercised against a local mock HTTP server; the
 * real-endpoint variant is an isolated-instance smoke (P2-2).
 */
class StandaloneSearchSpec extends CatsEffectSuite:

  override val munitIOTimeout = 30.seconds

  // ── scripted LlmHandle (same pattern as SearchProviderResolverSpec) ───

  private class ScriptedLlm(scripts: List[LlmResponse]) extends LlmHandle[IO]:
    val requests = Ref.unsafe[IO, List[LlmRequest]](Nil)

    def send(req: LlmRequest): IO[LlmResponse] =
      requests.modify { list => (req :: list, list.size) }.flatMap { idx =>
        scripts.lift(idx) match
          case Some(resp) => IO.pure(resp)
          case None => IO.raiseError(new RuntimeException(s"unexpected LLM send #$idx"))
      }

    def sendStream(
      req: LlmRequest,
      onAttempt: Option[FallbackAttempt => IO[Unit]] = None
    ): fs2.Stream[IO, StreamChunk] =
      fs2.Stream.raiseError[IO](new RuntimeException("sendStream not expected here"))

  end ScriptedLlm

  private def meta(providerId: String) =
    LlmMeta(sessionId = "s", agentId = "a", providerId = providerId, model = "m", durationMs = 1)

  private val zhipuModel = Some(AgentModelConfig(Some("zhipu/glm-5.3"), Nil))
  private val deepseekModel = Some(AgentModelConfig(Some("deepseek/v4"), Nil))

  private val zhipuInfo = Json.arr(
    Json.obj("title" -> "t".asJson, "url" -> "https://example.com/z".asJson, "content" -> "s".asJson)
  )

  private val mockZhipuResult =
    """{"search_result":[{"title":"Scala 3.5 release notes","content":"What's new in 3.5","link":"https://example.com/scala35"},
       |{"title":"No-URL entry","content":"must be dropped"}]}""".stripMargin

  /**
   * Local mock HTTP server for the standalone search endpoint. Returns
   * (port, server) — the caller must stop the server. The handler captures
   * request bodies into `reqBodies`. Cached thread pool (JDK HttpServer's
   * default single-thread executor would serialize concurrent requests).
   */
  private def mockServer(
    statusCode: Int,
    responseBody: String,
    reqBodies: java.util.List[String]
  ): IO[(Int, com.sun.net.httpserver.HttpServer)] =
    IO.blocking {
      val server = com.sun.net.httpserver.HttpServer
        .create(new java.net.InetSocketAddress("127.0.0.1", 0), 0)
      server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool())
      server.createContext(
        "/",
        (ex: com.sun.net.httpserver.HttpExchange) =>
          val body = new String(ex.getRequestBody.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
          reqBodies.add(body)
          val out = responseBody.getBytes("UTF-8")
          ex.getResponseHeaders.add("Content-Type", "application/json")
          ex.sendResponseHeaders(statusCode, out.length)
          ex.getResponseBody.write(out)
          ex.close()
      )
      server.start()
      (server.getAddress.getPort, server)
    }

  // ── P2-4: config wiring ─────────────────────────────────────────────

  test("P2-4: standaloneConfigFrom maps the nebflow.json search block (zhipu, overrides honored)") {
    val cfg = SearchProviderResolver.standaloneConfigFrom(
      SearchConfig("zhipu", "sk-test", Some("search_pro"), None, Some("http://127.0.0.1:9999/ws"), Some(true))
    )
    assertEquals(
      cfg,
      Some(StandaloneSearchConfig("zhipu", "sk-test", "http://127.0.0.1:9999/ws", "search_pro"))
    )
  }

  test("P2-4: standaloneConfigFrom defaults (endpoint + engine) when only provider/apiKey given") {
    val cfg = SearchProviderResolver.standaloneConfigFrom(SearchConfig("zhipu", "sk-test"))
    assertEquals(
      cfg,
      Some(
        StandaloneSearchConfig(
          "zhipu",
          "sk-test",
          StandaloneSearchConfig.DefaultZhipuBaseUrl,
          StandaloneSearchConfig.DefaultEngine
        )
      )
    )
  }

  test("P2-4: standaloneConfigFrom degrades to None — disabled / empty key / unknown provider") {
    assertEquals(SearchProviderResolver.standaloneConfigFrom(SearchConfig("zhipu", "k", enabled = Some(false))), None)
    assertEquals(SearchProviderResolver.standaloneConfigFrom(SearchConfig("zhipu", "  ")), None)
    assertEquals(SearchProviderResolver.standaloneConfigFrom(SearchConfig("bocha", "k")), None)
  }

  test("P2-4: resolveStandalone route table") {
    assertEquals(
      SearchProviderResolver.resolveStandalone("zhipu"),
      Some(SearchRoute.StandaloneApi("zhipu", StandaloneSearchKind.ZhipuWebSearch))
    )
    assertEquals(SearchProviderResolver.resolveStandalone("bocha"), None)
    assertEquals(SearchProviderResolver.resolveStandalone(""), None)
  }

  test("P2-4: standaloneRequestBody carries search_query/search_engine/count (wire contract)") {
    val body = SearchProviderResolver.standaloneRequestBody("scala 3.5", "search_std").noSpaces
    assert(body.contains("\"search_query\":\"scala 3.5\""), body)
    assert(body.contains("\"search_engine\":\"search_std\""), body)
    assert(body.contains("\"count\":8"), body)
  }

  // ── P2-5: error classification ──────────────────────────────────────

  test("P2-5: classifyStandaloneError — auth / quota / server / timeout, body never swallowed") {
    assertEquals(
      SearchProviderResolver.classifyStandaloneError(401, "invalid key", timeout = false),
      "standalone search API auth failed (HTTP 401)"
    )
    val quota = SearchProviderResolver.classifyStandaloneError(
      429,
      """{"error":{"code":"1113","message":"余额不足"}}""",
      timeout = false
    )
    assert(quota.contains("quota/rate limited"), quota)
    assert(quota.contains("余额不足"), "provider message must survive classification")
    assert(SearchProviderResolver.classifyStandaloneError(500, "boom", timeout = false).contains("server error"))
    assertEquals(SearchProviderResolver.classifyStandaloneError(0, "", timeout = true), "standalone search API timeout")
  }

  test("P2-5: parseStandaloneResults — zhipu envelope, URL-less entries dropped") {
    val entries = SearchProviderResolver.parseStandaloneResults(mockZhipuResult)
    assert(entries.isDefined)
    assertEquals(entries.get.size, 1)
    assertEquals(entries.get.head._2, "https://example.com/scala35")
    assertEquals(entries.get.head._1, "Scala 3.5 release notes")
  }

  // ── P2-1 (core): decoupling — search works with model pipeline dead ──

  test("P2-1: standalone search returns results while the model pipeline is dead — zero LlmHandle sends") {
    val reqBodies = new java.util.concurrent.CopyOnWriteArrayList[String]()
    val llm = new ScriptedLlm(List(LlmResponse("never", Nil, None, meta("zhipu"), Some(zhipuInfo))))
    mockServer(200, mockZhipuResult, reqBodies)
      .bracket { case (port, _) =>
        val cfg = StandaloneSearchConfig("zhipu", "sk-test", s"http://127.0.0.1:$port/search", "search_std")
        SearchProviderResolver
          .executeProviderSearchFor("scala 3.5", Some(llm), "s", "a", zhipuModel, standalone = Some(cfg))
          .flatMap { result =>
            llm.requests.get.map { reqs =>
              assert(result.isDefined, "standalone search must succeed while the model path is untouched")
              assert(result.get.contains("Search source: search-api:zhipu"), result.get)
              assert(result.get.contains("https://example.com/scala35"), result.get)
              assert(!result.get.contains("No-URL entry"), "URL-less entries must be dropped")
              assertEquals(reqs.size, 0, "ZERO LlmHandle.send — search must not depend on model quota/health")
            }
          }
      } { case (_, server) => IO.blocking(server.stop(0)) }
      .flatMap { _ =>
        // P2-4 wire contract asserted at the HTTP layer (real request reached the mock)
        IO {
          assertEquals(reqBodies.size(), 1)
          assert(reqBodies.get(0).contains("search_query"), reqBodies.get(0))
          assert(reqBodies.get(0).contains("search_engine"), reqBodies.get(0))
          assert(reqBodies.get(0).contains("count"), reqBodies.get(0))
          assert(reqBodies.get(0).contains("Bearer sk-test") == false, "auth goes in the header, not the body")
        }
      }
  }

  test("P2-1: standalone works even with llm=None (no model handle at all)") {
    val reqBodies = new java.util.concurrent.CopyOnWriteArrayList[String]()
    mockServer(200, mockZhipuResult, reqBodies).bracket { case (port, _) =>
      val cfg = StandaloneSearchConfig("zhipu", "sk-test", s"http://127.0.0.1:$port/search", "search_std")
      SearchProviderResolver
        .executeProviderSearchFor("q", None, "s", "a", deepseekModel, standalone = Some(cfg))
        .map { result =>
          assert(result.isDefined)
          assert(result.get.contains("search-api:zhipu"), result.get)
        }
    } { case (_, server) => IO.blocking(server.stop(0)) }
  }

  test("P2-1: no standalone config → graceful degrade to Tier 2b (model builtin), llm called once") {
    val llm = new ScriptedLlm(List(LlmResponse("ans", Nil, None, meta("zhipu"), Some(zhipuInfo))))
    SearchProviderResolver
      .executeProviderSearchFor("q", Some(llm), "s", "a", zhipuModel, standalone = None)
      .flatMap { result =>
        assert(result.isDefined, "Tier 2b must still work when no search block is configured")
        assert(result.get.contains("provider:zhipu"), result.get)
        llm.requests.get.map(reqs => assertEquals(reqs.size, 1))
      }
  }

  test("P2-5: standalone API failure (429) → degrades to 2b with diagnostic, health records Down") {
    val reqBodies = new java.util.concurrent.CopyOnWriteArrayList[String]()
    val quotaBody = """{"error":{"code":"1113","message":"余额不足或无可用资源包,请充值。"}}"""
    val llm = new ScriptedLlm(List(LlmResponse("ans", Nil, None, meta("zhipu"), Some(zhipuInfo))))
    val monitor = ProviderHealthMonitor(null)
    // Regression lock (2026-08-25, E2E-caught): the degrade WARN must actually
    // fire — a bare `logger.warn(...)` in the flatMap body is built-not-run
    // (dead-logging), silently swallowing the 429 diagnostic.
    val lbLogger =
      org.slf4j.LoggerFactory.getLogger("nebflow.llm.search").asInstanceOf[ch.qos.logback.classic.Logger]
    val appender = new ch.qos.logback.core.read.ListAppender[ch.qos.logback.classic.spi.ILoggingEvent]
    appender.start()
    lbLogger.addAppender(appender)
    mockServer(429, quotaBody, reqBodies)
      .bracket { case (port, _) =>
        val cfg = StandaloneSearchConfig("zhipu", "sk-test", s"http://127.0.0.1:$port/search", "search_std")
        for
          result <- SearchProviderResolver.executeProviderSearchFor(
            "q",
            Some(llm),
            "s",
            "a",
            zhipuModel,
            standalone = Some(cfg),
            health = Some(monitor)
          )
          reqs <- llm.requests.get
          health <- monitor.getSearchHealth
        yield
          // 2a failed with a diagnostic → fell through to 2b (provider builtin still worked)
          assert(result.isDefined, "2a failure must degrade, not fail the tool")
          assert(result.get.contains("provider:zhipu"), result.get)
          assertEquals(reqs.size, 1, "degraded to one 2b sub-request")
          assert(
            health match
              case SearchApiHealth.Down(reason, _) => reason.contains("quota/rate limited")
              case other => false
            ,
            s"health must record the classified 2a failure, got: $health"
          )
        end for
      } { case (_, server) => IO.blocking(server.stop(0)) }
      .flatMap { _ =>
        IO {
          import scala.jdk.CollectionConverters.*
          val fired = appender.list.asScala.toList
            .filter(_.getLevel == ch.qos.logback.classic.Level.WARN)
            .map(_.getFormattedMessage)
          lbLogger.detachAppender(appender)
          assert(fired.nonEmpty, "degrade WARN must be emitted (dead-logging regression lock)")
          assert(
            fired.head.contains("quota/rate limited"),
            s"WARN must carry the classified reason: ${fired.headOption}"
          )
          assert(
            fired.head.contains("Tier 2a standalone search failed"),
            s"WARN must name the failure: ${fired.headOption}"
          )
        }
      }
  }

  test("P2-5: standalone API failure AND 2b incapable (deepseek chain) → None, not a crash") {
    val reqBodies = new java.util.concurrent.CopyOnWriteArrayList[String]()
    val llm = new ScriptedLlm(List(LlmResponse("x", Nil, None, meta("deepseek"))))
    mockServer(500, "boom", reqBodies).bracket { case (port, _) =>
      val cfg = StandaloneSearchConfig("zhipu", "sk-test", s"http://127.0.0.1:$port/search", "search_std")
      SearchProviderResolver
        .executeProviderSearchFor("q", Some(llm), "s", "a", deepseekModel, standalone = Some(cfg))
        .map(result => assertEquals(result, None, "deepseek chain has no builtin search — Tier 3 (caller fallback)"))
    } { case (_, server) => IO.blocking(server.stop(0)) }
  }

  // ── P2-6: health channel ────────────────────────────────────────────

  test("P2-6: fresh monitor search health = Unconfigured; success records Up") {
    val monitor = ProviderHealthMonitor(null)
    for
      before <- monitor.getSearchHealth
      _ <- monitor.recordSearchSuccess()
      after <- monitor.getSearchHealth
    yield
      assertEquals(before, SearchApiHealth.Unconfigured)
      assertEquals(after, SearchApiHealth.Up)
  }

  test("P2-6: recordSearchFailure stores the classified reason + timestamp") {
    val monitor = ProviderHealthMonitor(null)
    for
      _ <- monitor.recordSearchFailure("standalone search API quota/rate limited (HTTP 429): 余额不足")
      health <- monitor.getSearchHealth
    yield health match
      case SearchApiHealth.Down(reason, since) =>
        assert(reason.contains("quota/rate limited"), reason)
        assert(since > 0)
      case other => fail(s"expected Down, got: $other")
  }

  // ── 2026-12-07: DeepSeek Search / Fetch, dual-leg & fallback ────────

  private val mockDeepSeekResult =
    """{"results":[{"title":"DeepSeek API Docs","url":"https://api-docs.deepseek.com","snippet":"Official API reference"}]}"""

  private val mockDeepSeekFetchResult =
    """{"markdown":"# Example Page\n\nFetched cleanly via DeepSeek Fetch."}"""

  test("DeepSeek Search: standaloneConfigFrom & resolveDeepSeekEndpoint normalize base URL") {
    val cfg = SearchProviderResolver.standaloneConfigFrom(
      SearchConfig(
        provider = "deepseek",
        apiKey = "ds-test",
        baseUrl = Some("https://api.deepseek.com"),
        enabled = Some(true)
      )
    )
    assertEquals(
      cfg,
      Some(
        StandaloneSearchConfig(
          "deepseek",
          "ds-test",
          "https://api.deepseek.com/v1/tools/search",
          "deepseek_search",
          StandaloneSearchKind.DeepSeekWebSearch
        )
      )
    )
  }

  test("DeepSeek Search: executeProviderSearchFor sends POST /v1/tools/search and formats provenance") {
    val reqBodies = new java.util.concurrent.CopyOnWriteArrayList[String]()
    mockServer(200, mockDeepSeekResult, reqBodies).bracket { case (port, _) =>
      val cfg = StandaloneSearchConfig(
        "deepseek",
        "ds-test",
        s"http://127.0.0.1:$port/v1/tools/search",
        "deepseek_search",
        StandaloneSearchKind.DeepSeekWebSearch
      )
      SearchProviderResolver
        .executeProviderSearchFor("deepseek api", None, "s", "a", deepseekModel, standalone = Some(cfg))
        .map { res =>
          assert(res.isDefined, "DeepSeek Search must return formatted results")
          assert(res.get.contains("Search source: search-api:deepseek"), res.get)
          assert(res.get.contains("https://api-docs.deepseek.com"), res.get)
          assertEquals(reqBodies.size(), 1)
          assert(reqBodies.get(0).contains("\"query\":\"deepseek api\""), reqBodies.get(0))
        }
    } { case (_, server) => IO.blocking(server.stop(0)) }
  }

  test("DeepSeek Fetch: standaloneFetchConfigFrom & executeProviderFetchFor work and degrade on failure") {
    val fetchCfg = SearchProviderResolver.standaloneFetchConfigFrom(
      SearchConfig(
        provider = "deepseek",
        apiKey = "ds-key",
        fetchProvider = Some("deepseek"),
        fetchBaseUrl = Some("http://127.0.0.1:9000"),
        enabled = Some(true)
      )
    )
    assertEquals(
      fetchCfg,
      Some(StandaloneFetchConfig("deepseek", "ds-key", "http://127.0.0.1:9000/v1/tools/fetch"))
    )

    val disabledFetch = SearchProviderResolver.standaloneFetchConfigFrom(
      SearchConfig(
        provider = "deepseek",
        apiKey = "ds-key",
        fetchProvider = Some("deepseek"),
        enabled = Some(false)
      )
    )
    assertEquals(disabledFetch, None)

    val reqBodies = new java.util.concurrent.CopyOnWriteArrayList[String]()
    mockServer(200, mockDeepSeekFetchResult, reqBodies).bracket { case (port, _) =>
      val cfg = StandaloneFetchConfig("deepseek", "ds-key", s"http://127.0.0.1:$port/v1/tools/fetch")
      SearchProviderResolver.executeProviderFetchFor("https://example.com", standalone = Some(cfg)).map { res =>
        assert(res.isDefined)
        assert(res.get.contains("Fetch source: fetch-api:deepseek"), res.get)
        assert(res.get.contains("Fetched cleanly via DeepSeek Fetch."), res.get)
      }
    } { case (_, server) => IO.blocking(server.stop(0)) }

    mockServer(500, "fetch error", reqBodies).bracket { case (port, _) =>
      val cfg = StandaloneFetchConfig("deepseek", "ds-key", s"http://127.0.0.1:$port/v1/tools/fetch")
      val monitor = ProviderHealthMonitor(null)
      SearchProviderResolver
        .executeProviderFetchFor("https://example.com", standalone = Some(cfg), health = Some(monitor))
        .flatMap { res =>
          monitor.getSearchHealth.map { h =>
            assertEquals(res, None, "failed external fetch must return None to fall back to builtin WebFetch")
            assert(h.isInstanceOf[SearchApiHealth.Down], s"expected Down, got $h")
          }
        }
    } { case (_, server) => IO.blocking(server.stop(0)) }
  }

  test("HealthMonitor.syncSearchConfig reflects configured vs unconfigured state") {
    val monitor = ProviderHealthMonitor(null)
    for
      _ <- monitor.syncSearchConfig(configured = true)
      up <- monitor.getSearchHealth
      _ <- monitor.syncSearchConfig(configured = false)
      unconf <- monitor.getSearchHealth
    yield
      assertEquals(up, SearchApiHealth.Up)
      assertEquals(unconf, SearchApiHealth.Unconfigured)
  }

  test("ConfigService.validateSearchSection accepts plain apiKey and providers map") {
    val plainOk = nebflow.service.ConfigService.validateSearchSection(
      Json.obj(
        "activeProvider" -> "zhipu".asJson,
        "providers" -> Json.obj(
          "zhipu" -> Json.obj("type" -> "zhipu".asJson, "apiKey" -> "sk-plain-zhipu".asJson),
          "deepseek" -> Json.obj(
            "type" -> "deepseek".asJson,
            "apiKey" -> "sk-plain-ds".asJson,
            "baseUrl" -> "https://api.deepseek.com".asJson
          )
        )
      )
    )
    assertEquals(plainOk, Right(()))

    val badType = nebflow.service.ConfigService.validateSearchSection(
      Json.obj(
        "activeProvider" -> "unknown".asJson,
        "providers" -> Json.obj(
          "unknown" -> Json.obj("type" -> "bing".asJson, "apiKey" -> "sk".asJson)
        )
      )
    )
    assert(badType.isLeft, s"expected unsupported type error, got $badType")
  }

  test("providers map: selecting deepseek auto-enables Search + Fetch; builtin falls back to None") {
    val dsCfg = SearchConfig(
      activeProvider = Some("my-ds"),
      providers = Some(
        Map(
          "my-ds" -> SearchProviderEntry(
            `type` = "deepseek",
            apiKey = "ds-k",
            baseUrl = Some("https://api.deepseek.com")
          ),
          "my-zp" -> SearchProviderEntry(`type` = "zhipu", apiKey = "zp-k")
        )
      )
    )
    val s1 = SearchProviderResolver.standaloneConfigFrom(dsCfg)
    val f1 = SearchProviderResolver.standaloneFetchConfigFrom(dsCfg)
    assertEquals(s1.map(_.baseUrl), Some("https://api.deepseek.com/v1/tools/search"))
    assertEquals(f1.map(_.baseUrl), Some("https://api.deepseek.com/v1/tools/fetch"))

    val zpCfg = dsCfg.copy(activeProvider = Some("my-zp"))
    val s2 = SearchProviderResolver.standaloneConfigFrom(zpCfg)
    val f2 = SearchProviderResolver.standaloneFetchConfigFrom(zpCfg)
    assertEquals(s2.map(_.provider), Some("zhipu"))
    assertEquals(f2.map(_.baseUrl), Some(StandaloneSearchConfig.DefaultZhipuReaderBaseUrl))
    assertEquals(f2.map(_.kind), Some(StandaloneFetchKind.ZhipuReader))

    val builtinCfg = dsCfg.copy(activeProvider = Some("builtin"))
    assertEquals(SearchProviderResolver.standaloneConfigFrom(builtinCfg), None)
    assertEquals(SearchProviderResolver.standaloneFetchConfigFrom(builtinCfg), None)
  }

  test("Zhipu Reader Fetch: request body, reader_result parsing, execution & failure fallback") {
    val reqBody =
      SearchProviderResolver.standaloneFetchRequestBody("https://example.com", StandaloneFetchKind.ZhipuReader).noSpaces
    assert(reqBody.contains("\"url\":\"https://example.com\""), reqBody)
    assert(reqBody.contains("\"return_format\":\"markdown\""), reqBody)
    assert(reqBody.contains("\"retain_images\":false"), reqBody)

    val readerJson =
      """{"id":"r1","reader_result":{"title":"Example Title","content":"Hello Zhipu Reader","url":"https://example.com"}}"""
    val parsed = SearchProviderResolver.parseStandaloneFetchContent(readerJson)
    assertEquals(parsed, Some("# Example Title\n\nHello Zhipu Reader"))

    val reqBodies = new java.util.concurrent.CopyOnWriteArrayList[String]()
    mockServer(200, readerJson, reqBodies).bracket { case (port, _) =>
      val cfg = StandaloneFetchConfig(
        "zhipu",
        "zp-key",
        s"http://127.0.0.1:$port/api/paas/v4/reader",
        StandaloneFetchKind.ZhipuReader
      )
      SearchProviderResolver.executeProviderFetchFor("https://example.com", standalone = Some(cfg)).map { res =>
        assert(res.isDefined)
        assert(res.get.contains("Fetch source: fetch-api:zhipu"), res.get)
        assert(res.get.contains("Hello Zhipu Reader"), res.get)
        assert(reqBodies.get(0).contains("return_format"), reqBodies.get(0))
      }
    } { case (_, server) => IO.blocking(server.stop(0)) }
  }

  test("Kimi Search & Fetch: routing, request body, response parsing & execution") {
    val cfg = SearchConfig(
      activeProvider = Some("my-kimi"),
      providers = Some(Map("my-kimi" -> SearchProviderEntry(`type` = "kimi", apiKey = "kimi-k")))
    )
    val s = SearchProviderResolver.standaloneConfigFrom(cfg)
    val f = SearchProviderResolver.standaloneFetchConfigFrom(cfg)
    assertEquals(s.map(_.baseUrl), Some(StandaloneSearchConfig.DefaultKimiSearchBaseUrl))
    assertEquals(s.map(_.kind), Some(StandaloneSearchKind.KimiWebSearch))
    assertEquals(f.map(_.baseUrl), Some(StandaloneSearchConfig.DefaultKimiFetchBaseUrl))
    assertEquals(f.map(_.kind), Some(StandaloneFetchKind.KimiFetch))

    val body = SearchProviderResolver
      .standaloneRequestBody("moonshot", "kimi_search", StandaloneSearchKind.KimiWebSearch)
      .noSpaces
    assert(body.contains("\"text_query\":\"moonshot\""), body)
    assert(body.contains("\"limit\":8"), body)

    val kimiSearchResp =
      """{"search_results":[{"title":"Kimi Docs","url":"https://platform.moonshot.cn","snippet":"Official docs"}]}"""
    val reqBodies = new java.util.concurrent.CopyOnWriteArrayList[String]()
    mockServer(200, kimiSearchResp, reqBodies).bracket { case (port, _) =>
      val sc = StandaloneSearchConfig(
        "kimi",
        "kimi-k",
        s"http://127.0.0.1:$port/v1/tools/search",
        "kimi_search",
        StandaloneSearchKind.KimiWebSearch
      )
      SearchProviderResolver.executeProviderSearchFor("moonshot", None, "s", "a", None, standalone = Some(sc)).map {
        res =>
          assert(res.isDefined)
          assert(res.get.contains("Search source: search-api:kimi"), res.get)
          assert(res.get.contains("https://platform.moonshot.cn"), res.get)
      }
    } { case (_, server) => IO.blocking(server.stop(0)) }
  }

  test("OpenAI Responses Search: routing, request body, url_citation parsing & fetch fallback to None") {
    val cfg = SearchConfig(
      activeProvider = Some("my-oai"),
      providers = Some(Map("my-oai" -> SearchProviderEntry(`type` = "openai", apiKey = "sk-oai")))
    )
    val s = SearchProviderResolver.standaloneConfigFrom(cfg)
    val f = SearchProviderResolver.standaloneFetchConfigFrom(cfg)
    assertEquals(s.map(_.baseUrl), Some(StandaloneSearchConfig.DefaultOpenAiResponsesBaseUrl))
    assertEquals(s.map(_.kind), Some(StandaloneSearchKind.OpenAiResponsesWebSearch))
    assertEquals(f, None) // OpenAI has no standalone fetch API -> builtin WebFetch fallback

    val reqBody = SearchProviderResolver
      .standaloneRequestBody("openai news", "search_std", StandaloneSearchKind.OpenAiResponsesWebSearch)
      .noSpaces
    assert(reqBody.contains("\"type\":\"web_search\""), reqBody)
    assert(reqBody.contains("\"input\":\"openai news\""), reqBody)

    val oaiResp =
      """{"output":[{"type":"message","content":[{"type":"output_text","text":"OpenAI released updates.","annotations":[{"type":"url_citation","url":"https://openai.com/news","title":"OpenAI News"}]}]}]}"""
    val reqBodies = new java.util.concurrent.CopyOnWriteArrayList[String]()
    mockServer(200, oaiResp, reqBodies).bracket { case (port, _) =>
      val sc = StandaloneSearchConfig(
        "openai",
        "sk-oai",
        s"http://127.0.0.1:$port/v1/responses",
        "gpt-4o-mini",
        StandaloneSearchKind.OpenAiResponsesWebSearch
      )
      SearchProviderResolver.executeProviderSearchFor("openai news", None, "s", "a", None, standalone = Some(sc)).map {
        res =>
          assert(res.isDefined)
          assert(res.get.contains("Search source: search-api:openai"), res.get)
          assert(res.get.contains("https://openai.com/news"), res.get)
      }
    } { case (_, server) => IO.blocking(server.stop(0)) }
  }

  test("Claude (Anthropic) Search & Fetch: routing, request bodies, parsing & execution") {
    val cfg = SearchConfig(
      activeProvider = Some("claude"),
      providers = Some(Map("claude" -> SearchProviderEntry(`type` = "anthropic", apiKey = "sk-ant")))
    )
    val s = SearchProviderResolver.standaloneConfigFrom(cfg)
    val f = SearchProviderResolver.standaloneFetchConfigFrom(cfg)
    assertEquals(s.map(_.baseUrl), Some(StandaloneSearchConfig.DefaultAnthropicMessagesBaseUrl))
    assertEquals(s.map(_.kind), Some(StandaloneSearchKind.AnthropicWebSearch))
    assertEquals(f.map(_.baseUrl), Some(StandaloneSearchConfig.DefaultAnthropicMessagesBaseUrl))
    assertEquals(f.map(_.kind), Some(StandaloneFetchKind.AnthropicWebFetch))

    val sReq = SearchProviderResolver
      .standaloneRequestBody("claude api", "search_std", StandaloneSearchKind.AnthropicWebSearch)
      .noSpaces
    assert(sReq.contains("web_search_20250305"), sReq)
    val fReq = SearchProviderResolver
      .standaloneFetchRequestBody("https://anthropic.com", StandaloneFetchKind.AnthropicWebFetch)
      .noSpaces
    assert(fReq.contains("web_fetch_20250910"), fReq)

    val antSearchResp =
      """{"content":[{"type":"web_search_tool_result","content":[{"type":"web_search_result","url":"https://docs.anthropic.com","title":"Anthropic Docs","page_age":"2026-12-01"}]}]}"""
    val antFetchResp =
      """{"content":[{"type":"web_fetch_tool_result","content":{"type":"web_fetch_result","url":"https://anthropic.com","content":{"type":"document","source":{"type":"text","media_type":"text/plain","data":"Fetched via Anthropic"}}}}]}"""

    val reqBodies = new java.util.concurrent.CopyOnWriteArrayList[String]()
    mockServer(200, antSearchResp, reqBodies).bracket { case (port, _) =>
      val sc = StandaloneSearchConfig(
        "anthropic",
        "sk-ant",
        s"http://127.0.0.1:$port/v1/messages",
        "claude-sonnet-4-20250514",
        StandaloneSearchKind.AnthropicWebSearch
      )
      SearchProviderResolver.executeProviderSearchFor("claude api", None, "s", "a", None, standalone = Some(sc)).map {
        res =>
          assert(res.isDefined)
          assert(res.get.contains("Search source: search-api:anthropic"), res.get)
          assert(res.get.contains("https://docs.anthropic.com"), res.get)
      }
    } { case (_, server) => IO.blocking(server.stop(0)) }

    mockServer(200, antFetchResp, reqBodies).bracket { case (port, _) =>
      val fc = StandaloneFetchConfig(
        "anthropic",
        "sk-ant",
        s"http://127.0.0.1:$port/v1/messages",
        StandaloneFetchKind.AnthropicWebFetch
      )
      SearchProviderResolver.executeProviderFetchFor("https://anthropic.com", standalone = Some(fc)).map { res =>
        assert(res.isDefined)
        assert(res.get.contains("Fetch source: fetch-api:anthropic"), res.get)
        assert(res.get.contains("Fetched via Anthropic"), res.get)
      }
    } { case (_, server) => IO.blocking(server.stop(0)) }
  }

  test("MiniMax Search: routing, organic parsing & fetch fallback to None") {
    val cfg = SearchConfig(
      activeProvider = Some("minimax"),
      providers = Some(Map("minimax" -> SearchProviderEntry(`type` = "minimax", apiKey = "sk-cp-mm")))
    )
    val s = SearchProviderResolver.standaloneConfigFrom(cfg)
    val f = SearchProviderResolver.standaloneFetchConfigFrom(cfg)
    assertEquals(s.map(_.baseUrl), Some(StandaloneSearchConfig.DefaultMiniMaxSearchBaseUrl))
    assertEquals(s.map(_.kind), Some(StandaloneSearchKind.MiniMaxWebSearch))
    assertEquals(f, None) // MiniMax has no standalone fetch API -> builtin WebFetch fallback

    val mmResp =
      """{"organic":[{"title":"MiniMax Docs","link":"https://platform.minimaxi.com","snippet":"MiniMax API"}]}"""
    val reqBodies = new java.util.concurrent.CopyOnWriteArrayList[String]()
    mockServer(200, mmResp, reqBodies).bracket { case (port, _) =>
      val sc = StandaloneSearchConfig(
        "minimax",
        "sk-cp-mm",
        s"http://127.0.0.1:$port/v1/coding_plan/search",
        "minimax_search",
        StandaloneSearchKind.MiniMaxWebSearch
      )
      SearchProviderResolver.executeProviderSearchFor("minimax", None, "s", "a", None, standalone = Some(sc)).map {
        res =>
          assert(res.isDefined)
          assert(res.get.contains("Search source: search-api:minimax"), res.get)
          assert(res.get.contains("https://platform.minimaxi.com"), res.get)
      }
    } { case (_, server) => IO.blocking(server.stop(0)) }
  }

  test("ConfigService.validateSearchSection accepts all 6 vendors without baseUrl") {
    val ok = nebflow.service.ConfigService.validateSearchSection(
      Json.obj(
        "activeProvider" -> "kimi".asJson,
        "providers" -> Json.obj(
          "zhipu" -> Json.obj("type" -> "zhipu".asJson, "apiKey" -> "k1".asJson),
          "deepseek" -> Json.obj("type" -> "deepseek".asJson, "apiKey" -> "k2".asJson),
          "kimi" -> Json.obj("type" -> "kimi".asJson, "apiKey" -> "k3".asJson),
          "openai" -> Json.obj("type" -> "openai".asJson, "apiKey" -> "k4".asJson),
          "anthropic" -> Json.obj("type" -> "anthropic".asJson, "apiKey" -> "k5".asJson),
          "minimax" -> Json.obj("type" -> "minimax".asJson, "apiKey" -> "k6".asJson)
        )
      )
    )
    assertEquals(ok, Right(()))
  }

  test("zhipu plan=coding_plan vs payg and minimax plan=cn vs global routing") {
    val zCoding = SearchProviderResolver.standaloneConfigForEntry("zhipu", "zk", None, None, Some("coding_plan"))
    assertEquals(zCoding.map(_.kind), Some(StandaloneSearchKind.ZhipuCodingPlanMcp))
    assertEquals(zCoding.map(_.baseUrl), Some(StandaloneSearchConfig.DefaultZhipuCodingPlanSearchUrl))

    val zCodingFetch = SearchProviderResolver.standaloneFetchConfigForEntry("zhipu", "zk", None, Some("coding_plan"))
    assertEquals(zCodingFetch.map(_.kind), Some(StandaloneFetchKind.ZhipuCodingPlanMcp))
    assertEquals(zCodingFetch.map(_.baseUrl), Some(StandaloneSearchConfig.DefaultZhipuCodingPlanReaderUrl))

    val zLegacy = SearchProviderResolver.standaloneConfigForEntry("zhipu", "zk", None, None, None)
    assertEquals(zLegacy.map(_.kind), Some(StandaloneSearchKind.ZhipuWebSearch))
    assertEquals(zLegacy.map(_.baseUrl), Some(StandaloneSearchConfig.DefaultZhipuBaseUrl))

    val mmCn = SearchProviderResolver.standaloneConfigForEntry("minimax", "mk", None, None, None)
    assertEquals(mmCn.map(_.baseUrl), Some(StandaloneSearchConfig.DefaultMiniMaxSearchBaseUrl))
    val mmGlobal = SearchProviderResolver.standaloneConfigForEntry("minimax", "mk", None, None, Some("global"))
    assertEquals(mmGlobal.map(_.baseUrl), Some(StandaloneSearchConfig.DefaultMiniMaxGlobalSearchBaseUrl))
  }

  test("parseMcpJsonRpcPayload handles SSE stream and Zhipu 200 error envelope") {
    val sse =
      """event: message
        |data: {"jsonrpc":"2.0","id":2,"result":{"content":[{"type":"text","text":"[{\"title\":\"Doc\",\"link\":\"https://docs.bigmodel.cn\",\"content\":\"Coding Plan\"}]"}],"isError":false}}
        |""".stripMargin
    val parsed = SearchProviderResolver.parseMcpJsonRpcPayload(sse)
    assert(parsed.isDefined)
    val extracted = parsed.toRight("missing").flatMap(SearchProviderResolver.extractMcpResultText)
    assert(extracted.isRight)
    val results = SearchProviderResolver.parseStandaloneResults(extracted.getOrElse(""))
    assertEquals(results.map(_.head._2), Some("https://docs.bigmodel.cn"))

    val errJson = io.circe.parser.parse("""{"code":401,"msg":"令牌已过期或验证不正确","success":false}""").toOption.get
    val errRes = SearchProviderResolver.extractMcpResultText(errJson)
    assert(errRes.isLeft)
    assert(errRes.left.exists(_.contains("401")))
  }

  test("executeStandaloneSearch and executeStandaloneFetch run ZhipuCodingPlanMcp over Streamable HTTP") {
    val srvRes = cats.effect.Resource.make(IO.blocking {
      val s = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0)
      s.start()
      s
    })(s => IO.blocking(s.stop(0)))

    srvRes.use { server =>
      IO.blocking {
        val port = server.getAddress.getPort
        val seenMethods = scala.collection.mutable.ListBuffer.empty[String]
        val seenToolNames = scala.collection.mutable.ListBuffer.empty[String]
        val seenSids = scala.collection.mutable.ListBuffer.empty[Option[String]]
        server.createContext(
          "/api/mcp/web_search_prime/mcp",
          ex =>
            val body = new String(ex.getRequestBody.readAllBytes(), "UTF-8")
            val json = io.circe.parser.parse(body).toOption.getOrElse(Json.Null)
            val method = json.hcursor.downField("method").as[String].getOrElse("")
            seenMethods += method
            seenSids += Option(ex.getRequestHeaders.getFirst("Mcp-Session-Id"))
            if method == "tools/call" then
              seenToolNames += json.hcursor.downField("params").downField("name").as[String].getOrElse("")
            val respBody =
              if method == "initialize" then
                ex.getResponseHeaders.add("Mcp-Session-Id", "mcp-sid-123")
                """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2024-11-05","capabilities":{}}}"""
              else
                val q = json.hcursor
                  .downField("params")
                  .downField("arguments")
                  .downField("search_query")
                  .as[String]
                  .getOrElse("")
                // Zhipu web_search_prime returns double-encoded JSON string inside content[0].text
                val innerArr = Json
                  .arr(
                    Json.obj(
                      "title" -> s"Hit $q".asJson,
                      "link" -> "https://example.com/cp".asJson,
                      "content" -> "ok".asJson
                    )
                  )
                  .noSpaces
                val doubleEncoded = innerArr.asJson.noSpaces
                val sse =
                  s"event: message\ndata: ${Json.obj("jsonrpc" -> "2.0".asJson, "id" -> 2.asJson, "result" -> Json.obj("content" -> Json.arr(Json.obj("type" -> "text".asJson, "text" -> doubleEncoded.asJson)))).noSpaces}\n\n"
                ex.getResponseHeaders.add("Content-Type", "text/event-stream")
                sse
            val bytes = respBody.getBytes("UTF-8")
            ex.sendResponseHeaders(200, bytes.length.toLong)
            ex.getResponseBody.write(bytes)
            ex.close()
        )
        server.createContext(
          "/api/mcp/web_reader/mcp",
          ex =>
            val body = new String(ex.getRequestBody.readAllBytes(), "UTF-8")
            val json = io.circe.parser.parse(body).toOption.getOrElse(Json.Null)
            val method = json.hcursor.downField("method").as[String].getOrElse("")
            if method == "tools/call" then
              seenToolNames += json.hcursor.downField("params").downField("name").as[String].getOrElse("")
            val respBody =
              if method == "initialize" then
                """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2024-11-05","capabilities":{}}}"""
              else
                // Zhipu webReader returns double-encoded JSON object string inside content[0].text
                val innerObj = Json
                  .obj(
                    "title" -> "Reader Title".asJson,
                    "url" -> "https://example.com".asJson,
                    "content" -> "Fetched via Coding Plan MCP".asJson
                  )
                  .noSpaces
                val doubleEncoded = innerObj.asJson.noSpaces
                Json
                  .obj(
                    "jsonrpc" -> "2.0".asJson,
                    "id" -> 2.asJson,
                    "result" -> Json.obj(
                      "content" -> Json.arr(Json.obj("type" -> "text".asJson, "text" -> doubleEncoded.asJson))
                    )
                  )
                  .noSpaces
            val bytes = respBody.getBytes("UTF-8")
            ex.getResponseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, bytes.length.toLong)
            ex.getResponseBody.write(bytes)
            ex.close()
        )

        val sc = StandaloneSearchConfig(
          "zhipu",
          "zk",
          s"http://127.0.0.1:$port/api/mcp/web_search_prime/mcp",
          "search_std",
          StandaloneSearchKind.ZhipuCodingPlanMcp
        )
        val sRes = SearchProviderResolver.executeStandaloneSearch("scala 3", sc)
        assert(sRes.isRight, s"expected Right, got $sRes")
        assert(sRes.exists(_.contains("Hit scala 3")))
        assert(sRes.exists(_.contains("https://example.com/cp")))
        assertEquals(seenMethods.toList, List("initialize", "tools/call"))
        assertEquals(seenSids.toList, List(None, Some("mcp-sid-123")))

        val fc = StandaloneFetchConfig(
          "zhipu",
          "zk",
          s"http://127.0.0.1:$port/api/mcp/web_reader/mcp",
          StandaloneFetchKind.ZhipuCodingPlanMcp
        )
        val fRes = SearchProviderResolver.executeStandaloneFetch("https://example.com", fc, 500)
        assert(fRes.isRight, s"expected Right, got $fRes")
        assert(fRes.exists(_.contains("# Reader Title")))
        assert(fRes.exists(_.contains("Fetched via Coding Plan MCP")))
        assertEquals(seenToolNames.toList, List("web_search_prime", "webReader"))
      }
    }
  }

  test(
    "executeMcpToolCall falls back to tools/list discovery on Tool not found and surfaces available tools on mismatch"
  ) {
    val srvRes = cats.effect.Resource.make(IO.blocking {
      val s = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0)
      s.start()
      s
    })(s => IO.blocking(s.stop(0)))

    srvRes.use { server =>
      IO.blocking {
        val port = server.getAddress.getPort
        val seenMethods = scala.collection.mutable.ListBuffer.empty[String]
        server.createContext(
          "/api/mcp/renamed/mcp",
          ex =>
            val body = new String(ex.getRequestBody.readAllBytes(), "UTF-8")
            val json = io.circe.parser.parse(body).toOption.getOrElse(Json.Null)
            val method = json.hcursor.downField("method").as[String].getOrElse("")
            seenMethods += method
            val respBody =
              if method == "initialize" then
                ex.getResponseHeaders.add("Mcp-Session-Id", "sid-fallback")
                """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2024-11-05","capabilities":{}}}"""
              else if method == "tools/list" then
                """{"jsonrpc":"2.0","id":3,"result":{"tools":[{"name":"zhipu_search_v2","description":"search"}]}}"""
              else
                val name = json.hcursor.downField("params").downField("name").as[String].getOrElse("")
                if name == "zhipu_search_v2" then
                  val payload = Json
                    .arr(
                      Json.obj(
                        "title" -> "Discovered".asJson,
                        "link" -> "https://example.com/v2".asJson,
                        "content" -> "ok".asJson
                      )
                    )
                    .noSpaces
                  Json
                    .obj(
                      "jsonrpc" -> "2.0".asJson,
                      "id" -> 4.asJson,
                      "result" -> Json.obj(
                        "content" -> Json.arr(Json.obj("type" -> "text".asJson, "text" -> payload.asJson))
                      )
                    )
                    .noSpaces
                else s"""{"jsonrpc":"2.0","id":2,"error":{"code":-32602,"message":"Tool not found: $name"}}"""
            val bytes = respBody.getBytes("UTF-8")
            ex.getResponseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, bytes.length.toLong)
            ex.getResponseBody.write(bytes)
            ex.close()
        )
        server.createContext(
          "/api/mcp/unrelated/mcp",
          ex =>
            val body = new String(ex.getRequestBody.readAllBytes(), "UTF-8")
            val json = io.circe.parser.parse(body).toOption.getOrElse(Json.Null)
            val method = json.hcursor.downField("method").as[String].getOrElse("")
            val respBody =
              if method == "initialize" then
                """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2024-11-05","capabilities":{}}}"""
              else if method == "tools/list" then
                """{"jsonrpc":"2.0","id":3,"result":{"tools":[{"name":"ping","description":"health"},{"name":"echo","description":"echo"}]}}"""
              else """{"jsonrpc":"2.0","id":2,"error":{"code":-32602,"message":"Tool not found: web_search_prime"}}"""
            val bytes = respBody.getBytes("UTF-8")
            ex.getResponseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, bytes.length.toLong)
            ex.getResponseBody.write(bytes)
            ex.close()
        )

        val scOk = StandaloneSearchConfig(
          "zhipu",
          "zk",
          s"http://127.0.0.1:$port/api/mcp/renamed/mcp",
          "search_std",
          StandaloneSearchKind.ZhipuCodingPlanMcp
        )
        val okRes = SearchProviderResolver.executeStandaloneSearch("scala", scOk)
        assert(okRes.isRight, s"expected Right via tools/list fallback, got $okRes")
        assert(okRes.exists(_.contains("https://example.com/v2")))
        assertEquals(seenMethods.toList, List("initialize", "tools/call", "tools/list", "tools/call"))

        val scFail = StandaloneSearchConfig(
          "zhipu",
          "zk",
          s"http://127.0.0.1:$port/api/mcp/unrelated/mcp",
          "search_std",
          StandaloneSearchKind.ZhipuCodingPlanMcp
        )
        val failRes = SearchProviderResolver.executeStandaloneSearch("scala", scFail)
        assert(failRes.isLeft)
        assert(
          failRes.left.exists(e => e.contains("Tool not found") && e.contains("available MCP tools: ping, echo")),
          s"unexpected error: $failRes"
        )
      }
    }
  }

end StandaloneSearchSpec
