package nebflow.gateway

import cats.effect.IO
import io.circe.Json
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.core.BotRecord
import nebflow.core.msgtokens.MsgTokenRegistry
import nebflow.core.project.ProjectDef
import nebflow.core.scheduler.{ScheduledTask, ScheduledTaskStore}

class ConsoleQuoteResolverSpec extends CatsEffectSuite:

  test("author references expand short bodies, fold long bodies with queryable handles, and mark missing IDs") {
    val root = os.temp.dir(prefix = "console-quote-")
    val store = new ScheduledTaskStore(root / "tasks")
    val registry = new MsgTokenRegistry(root / "sessions", () => true)
    val body = "完整正文\n第二行\t原样"
    val long = "长文" * 2500
    val shortTodo =
      ScheduledTask.create("other", body, 1L, None, None, Some("标题")).copy(kind = Some("todo"), detail = Some(body))
    val longTodo =
      ScheduledTask.create("other", long, 1L, None, None, Some("长标题")).copy(kind = Some("todo"), detail = Some(long))
    (for
      _ <- store.addTask(shortTodo)
      _ <- store.addTask(longTodo)
      short <- ConsoleQuoteResolver.resolve(s"#标题·${shortTodo.id} 执行", store, registry)
      folded <- ConsoleQuoteResolver.resolve(s"#长标题·${longTodo.id} 执行", store, registry)
      recovered <- store.findTaskById(longTodo.id)
      missing <- ConsoleQuoteResolver.resolve("#不存在·deadbeef 执行", store, registry)
      card <- registry.mint(Some("source-session"), body)
      expanded <- ConsoleQuoteResolver.resolve(card.get.token, store, registry)
      longCard <- registry.mint(Some("source-session"), long)
      foldedCard <- ConsoleQuoteResolver.resolve(longCard.get.token, store, registry)
      lookedUp <- registry.lookup(longCard.get.token)
      badCard <- ConsoleQuoteResolver.resolve("{{msg:deadbeef-000001|missing}}", store, registry)
    yield
      assert(short.contains(body), short)
      assert(folded.contains("已折叠") && folded.contains(longTodo.id) && !folded.contains(long), folded)
      assertEquals(recovered.flatMap(_.detail), Some(long))
      assert(missing.contains("引用未能解析"), missing)
      assert(expanded.contains(body), expanded)
      assert(
        foldedCard.contains("已折叠") && foldedCard.contains("/api/sessions/msg-token/") && !foldedCard.contains(long),
        foldedCard
      )
      assertEquals(lookedUp.map(_.text), Some(long))
      assert(badCard.contains("引用未能解析"), badCard)
    ).guarantee(IO.blocking(os.remove.all(root)))
  }

  test("channel-only token stripping does not affect console quote resolution of a real minted card") {
    val root = os.temp.dir(prefix = "console-quote-channel-boundary-")
    val registry = new MsgTokenRegistry(root / "sessions", () => true)
    val body = "这条消息由真实注册表铸牌，控制台仍显示完整正文。"
    (for
      minted <- registry.mint(Some("source-session"), body)
      card = minted.getOrElse(fail("registry did not mint a valid message card"))
      resolved <- registry.resolveForConsole(card.token)
    yield
      assert(resolved.contains(body), s"console resolution must preserve the cited message: $resolved")
      assert(resolved.contains("来自 作者"), s"console expansion retains its attribution header: $resolved")
      val preservedRule = "{{not_a_token}}"
      assertEquals(nebflow.social.outbound.OutboundText.toPlain(preservedRule), preservedRule)
      assert(!resolved.contains("{{msg:"), "the valid card was expanded, not passed to the outbound channel filter")
    ).guarantee(IO.blocking(os.remove.all(root)))
  }

  test("structured snapshots retain short text, long query handles, missing markers and media metadata") {
    val root = os.temp.dir(prefix = "structured-quote-")
    val registry = new MsgTokenRegistry(root / "sessions", () => true)
    def ref(text: String, complete: Boolean) = Json.obj(
      "source" -> Json.obj("messageId" -> "row-1".asJson, "senderName" -> "author".asJson),
      "content" -> Json.obj(
        "fullText" -> text.asJson,
        "fullTextComplete" -> complete.asJson,
        "attachments" -> Json.arr(
          Json.obj(
            "type" -> "image".asJson,
            "name" -> "a.png".asJson,
            "path" -> (root / "missing" / "a.png").toString.asJson
          )
        ),
        "itemIndex" -> 1.asJson,
        "itemTotal" -> 3.asJson
      )
    )
    val short = ("abc" * 800) + "\tEND"
    val long = ("long text " * 600) + "THE END"
    (for
      small <- ConsoleQuoteResolver.structured(ref(short, true), "receiving-session", registry)
      large <- ConsoleQuoteResolver.structured(ref(long, true), "receiving-session", registry)
      core = "msg-token/([0-9a-f]{8}-[0-9]{6})".r.findFirstMatchIn(large).get.group(1)
      lookup <- registry.lookup(core)
      missing <- ConsoleQuoteResolver.structured(ref("", false), "receiving-session", registry)
      legacy <- ConsoleQuoteResolver.structured(ref("possibly truncated", false), "receiving-session", registry)
    yield
      assert(small.contains(short), small)
      assert(small.contains("a.png") && small.contains("本机不可用") && small.contains("2/3"), small)
      assert(large.contains("已折叠") && !large.contains(long), large)
      assertEquals(lookup.map(_.text), Some(long))
      assert(missing.contains("引用未能解析"), missing)
      assert(legacy.contains("引用未能解析"), legacy)
    ).guarantee(IO.blocking(os.remove.all(root)))
  }

  test("quoted local image path resolves to an absolute readable file") {
    val root = os.temp.dir(prefix = "quote-image-")
    val image = root / "sample.png"
    os.write(image, "image-bytes")
    val registry = new MsgTokenRegistry(root / "sessions", () => true)
    val ref = Json.obj(
      "source" -> Json.obj("messageId" -> "image".asJson),
      "content" -> Json.obj(
        "fullText" -> "image".asJson,
        "fullTextComplete" -> true.asJson,
        "attachments" -> Json.arr(
          Json.obj("type" -> "image".asJson, "name" -> "sample.png".asJson, "path" -> image.toString.asJson)
        )
      )
    )
    ConsoleQuoteResolver
      .structured(ref, "session", registry)
      .map { out =>
        assert(out.contains("本机可读绝对路径"), out)
        assert(out.contains(image.toNIO.toRealPath().toString), out)
      }
      .guarantee(IO.blocking(os.remove.all(root)))
  }

  test("temp-session @project expansion resolves longest project name to workspace path without breaking emails") {
    val projects = List(
      ProjectDef(name = "stand", workspace = """D:\stand\stand""", agentFile = "AGENTS.md", createdAt = 1L),
      ProjectDef(name = "stand dev", workspace = """D:\stand\stand-dev""", agentFile = "AGENTS.md", createdAt = 2L),
      ProjectDef(name = "empty-ws", workspace = "", agentFile = "AGENTS.md", createdAt = 3L)
    )
    assertEquals(
      ConsoleQuoteResolver.expandTempProjectMentions("请看@stand 的代码", projects),
      """请看@stand (D:\stand\stand) 的代码"""
    )
    assertEquals(
      ConsoleQuoteResolver.expandTempProjectMentions("check @stand dev and @STAND", projects),
      """check @stand dev (D:\stand\stand-dev) and @STAND (D:\stand\stand)"""
    )
    assertEquals(
      ConsoleQuoteResolver.expandTempProjectMentions("email user@stand and @unknown and @empty-ws", projects),
      "email user@stand and @unknown and @empty-ws"
    )
  }

  test(
    "temp-session #project (and @project compat) expansion includes workspace path, device/platform, and responsible Bot"
  ):
    val projects = List(
      ProjectDef(
        name = "PsCubeProj",
        workspace = """D:\proj\pscube""",
        agentFile = "AGENTS.md",
        createdAt = 1L,
        device = Some("dev-win")
      ),
      ProjectDef(
        name = "SharedProj",
        workspace = "/srv/shared",
        agentFile = "AGENTS.md",
        createdAt = 2L,
        device = Some("dev-mac")
      ),
      ProjectDef(
        name = "StandCore",
        workspace = """D:\stand\stand""",
        agentFile = "AGENTS.md",
        createdAt = 3L,
        device = Some("dev-win")
      )
    )
    val bots = List(
      BotRecord(
        id = "bot-default",
        name = "Stand",
        sessionId = "bot-sess-default",
        createdAt = 1L,
        updatedAt = 1L,
        isDefault = true
      ),
      BotRecord(
        id = "bot-pscube",
        name = "PsCube",
        sessionId = "bot-sess-pscube",
        createdAt = 2L,
        updatedAt = 2L,
        projectIds = List("PsCubeProj", "SharedProj")
      ),
      BotRecord(
        id = "bot-ops",
        name = "OpsBot",
        sessionId = "bot-sess-ops",
        createdAt = 3L,
        updatedAt = 3L,
        projectIds = List("SharedProj")
      )
    )
    val devInfo = Map(
      "dev-win" -> ("DESKTOP-SPE3UDA", "windows"),
      "dev-mac" -> ("MacBook", "macos")
    )
    val expandedHash = ConsoleQuoteResolver.expandTempProjectMentions(
      text = "请处理 #PsCubeProj 和 #SharedProj 以及 #StandCore",
      projects = projects,
      bots = bots,
      deviceInfo = devInfo,
      selfDeviceId = Some("dev-win"),
      includeContextDetails = true
    )
    assert(
      expandedHash.contains(
        """#PsCubeProj (路径: D:\proj\pscube | 设备: DESKTOP-SPE3UDA · windows | 负责 Bot: PsCube (id: bot-pscube))"""
      ),
      expandedHash
    )
    assert(
      expandedHash.contains(
        "#SharedProj (路径: /srv/shared | 设备: MacBook · macos | 负责 Bot: PsCube (id: bot-pscube)、OpsBot (id: bot-ops))"
      ),
      expandedHash
    )
    assert(
      expandedHash.contains(
        """#StandCore (路径: D:\stand\stand | 设备: DESKTOP-SPE3UDA · windows | 负责 Bot: 无专属 Bot，默认主控 Stand (id: bot-default))"""
      ),
      expandedHash
    )
    val expandedAt = ConsoleQuoteResolver.expandTempProjectMentions(
      text = "兼容旧符号 @PsCubeProj，忽略 #PsCubeProj·deadbeef 和 user@PsCubeProj",
      projects = projects,
      bots = bots,
      deviceInfo = devInfo,
      selfDeviceId = Some("dev-win"),
      includeContextDetails = true
    )
    assert(
      expandedAt.contains(
        """@PsCubeProj (路径: D:\proj\pscube | 设备: DESKTOP-SPE3UDA · windows | 负责 Bot: PsCube (id: bot-pscube))"""
      ),
      expandedAt
    )
    assert(expandedAt.contains("#PsCubeProj·deadbeef"), expandedAt)
    assert(expandedAt.contains("user@PsCubeProj"), expandedAt)
end ConsoleQuoteResolverSpec
