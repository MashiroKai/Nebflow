package nebflow.gateway.rest

import nebflow.gateway.*
import nebflow.actor.{ActorSystem, InteractionHubCommand, InteractionKind, InteractionReply, InteractionRequest}
import nebflow.agent.{InteractionHub, SharedResources}
import nebflow.llm.ModelCandidate
import nebflow.shared.{NebflowServiceConfig, ServiceLlmConfig}
import cats.effect.Ref
import io.circe.Json
import io.circe.syntax.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.multipart.{Multipart, Part}

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import munit.CatsEffectSuite
import nebflow.core.tools.AskUserQuestionTool
import nebflow.shared.{AttachContract, PathUtil}

import java.nio.file.Files
import scala.concurrent.duration.*

/**
 * askuser-dragdrop 实施批（2026-10-19，批 #551）配对 spec：`POST /api/askuser/attachments`
 * 上传域的**判据面**。路由本体是薄壳（鉴权 / hub 闸 / multipart 解码在
 * `AskUserAttachmentRoutes.routes`），判据按该文件自己的约定「spec 直取」——
 * 纯闸（计数 / 并发 / 尺寸）、文件名清洗、seq 命名、出向记录行、台账推进、
 * 惰性孤儿清扫（真盘，`PathUtil.setDataRoot` 换临时根）。
 *
 * 🔴 与既有 spec 的分工（禁重复层）：
 *   - `AskUserHistoryAttachmentsSpec`：askUser 落盘行的 attachments 键（帧解析层 +
 *     盘上字节）——历史恢复腿；
 *   - `AskUserAnswerPersistSpec`：`UiMessage.AskUser` 类型层编码/解码；
 *   - 本 spec：**上传受理域**（端点闸 + 落盘布局 + 清扫），与两者零重叠。
 *
 * 端到端链路（浏览器拖入 → XHR 上传 → 落盘 → 作答帧携带 → 终验）由
 * `tests/askuser-attach.spec.mjs` 覆盖（前端面 + 端点集成，Playwright）。
 */
class AskUserAttachmentRoutesSpec extends CatsEffectSuite:

  private val RID = "asknb-e2e0001"

  test("route accepts authenticated accounts and preserves upload ownership; rejects missing credentials") {
    val tmp = os.temp.dir(prefix = "ask-route-")
    val original = PathUtil.dataRoot
    PathUtil.setDataRoot(tmp)
    val system = ActorSystem("ask-route-test")
    try
      (for
        sessions <- GatewaySessionStore.create()
        accountA <- sessions.create("account-A", GatewaySessionStore.OriginRelayMint, "test")
        accountB <- sessions.create("account-B", GatewaySessionStore.OriginRelayMint, "test")
        hub <- system.spawn(InteractionHub(), "ask-route-hub")
        resources = SharedResources(
          llm = null,
          dispatcher = null,
          sessionStore = null,
          projectRoot = tmp,
          thinkingConfigRef = null,
          rateLimiter = null,
          fileChangeTracker = null,
          contextWindow = 100000,
          agentLibrary = null,
          taskStore = null,
          historyArchiver = null,
          fileLockManager = null,
          sessionModelOverrides = Ref.unsafe[IO, Map[String, ModelCandidate]](Map.empty),
          providerRegistry = null,
          healthMonitor = null,
          actorSystem = system,
          voiceMutedRef = Ref.unsafe[IO, Boolean](false)
        )
        _ <- resources.interactionHubRef.set(Some(hub))
        _ <- hub ! InteractionHubCommand.RegisterRoot("chat-uuid", (_: Json) => IO.unit)
        _ <- hub ! InteractionHubCommand.Request(
          InteractionRequest(
            requestId = RID,
            kind = InteractionKind.AskUser,
            payload =
              Json.obj("type" -> "askUser".asJson, "items" -> Json.arr(Json.obj("question" -> "attach".asJson))),
            reply = InteractionReply.AskUserReply(None),
            rootSessionId = "chat-uuid",
            sourceAgent = "Nebula",
            sourceSession = "chat-uuid"
          )
        )
        _ <- hub.?[Option[nebflow.actor.AttachGate]](r => InteractionHubCommand.AttachGateOf(RID, r)).flatMap {
          case Some(_) => IO.unit
          case None => IO.raiseError(new IllegalStateException("pending card not registered"))
        }
        api = new RestApiRoutes(
          tokenRef = Ref.unsafe[IO, String]("fixture-token"),
          sessions = sessions,
          configRef =
            Ref.unsafe[IO, NebflowServiceConfig](NebflowServiceConfig(llm = ServiceLlmConfig(providers = Map.empty))),
          sharedResources = resources,
          sessionStore = null,
          wsRoutes = null
        ).routes
        makeRequest = (name: String, content: String) =>
          val body = Multipart[IO](
            Vector(Part.fileData[IO]("file", name, fs2.Stream.emits(content.getBytes("UTF-8")).covary[IO])),
            org.http4s.multipart.Boundary("fixture-boundary")
          )
          Request[IO](Method.POST, Uri.unsafeFromString(s"/askuser/attachments?requestId=$RID"))
            .withEntity(body)(EntityEncoder.multipartEncoder[IO])
            .withHeaders(body.headers)
        anonymous <- api(makeRequest("x.jpg", "x")).value
        chatOnly <- api(makeRequest("x.jpg", "x").addCookie(GatewaySessionStore.CookieName, "chat-uuid")).value
        first <- api(
          makeRequest("截屏 11.24.jpg", "first").addCookie(GatewaySessionStore.CookieName, accountA.sessionId)
        ).value
        firstJson <- first.get.as[Json]
        second <- api(
          makeRequest("second.jpg", "second").addCookie(GatewaySessionStore.CookieName, accountB.sessionId)
        ).value
        secondJson <- second.get.as[Json]
        rawName = "截屏 11.24.jpg"
        rawMultipart =
          s"--browser-boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"$rawName\"\r\nContent-Type: image/jpeg\r\n\r\nbrowser-bytes\r\n--browser-boundary--\r\n"
            .getBytes(java.nio.charset.StandardCharsets.UTF_8)
        rawRequest = Request[IO](Method.POST, Uri.unsafeFromString(s"/askuser/attachments?requestId=$RID"))
          .withBodyStream(fs2.Stream.emits(rawMultipart).covary[IO])
          .putHeaders(
            Header.Raw(org.typelevel.ci.CIString("Content-Type"), "multipart/form-data; boundary=browser-boundary")
          )
          .addCookie(GatewaySessionStore.CookieName, accountA.sessionId)
        rawResponse <- api(rawRequest).value
        _ = assertEquals(rawResponse.get.status, Status.Ok)
        rawJson <- rawResponse.get.as[Json]
        _ = println(s"UTF8_FILENAME_RESPONSE=${rawJson.hcursor.get[String]("name").toOption.get}")
        store = OwnerStore.forDataRoot(tmp.toNIO)
        rawPath = os.Path(rawJson.hcursor.get[String]("path").toOption.get)
        rawOwner <- store.resolveResource("attachment", s"chat-uuid/ask-$RID/${rawPath.last}")
        _ = assertEquals(rawJson.hcursor.get[String]("name").toOption, Some(rawName))
        _ = assertEquals(rawOwner, Some("account-A"))
        _ = assert(ResourceKey.from(rawPath.last).isRight)
        _ = assert(rawPath.last.matches("[0-9]+-[0-9a-f]{64}"))
        _ = assertEquals(os.read(rawPath), "browser-bytes")
        firstPath = os.Path(firstJson.hcursor.get[String]("path").toOption.get)
        secondPath = os.Path(secondJson.hcursor.get[String]("path").toOption.get)
        firstOwner <- store.resolveResource("attachment", s"chat-uuid/ask-$RID/${firstPath.last}")
        secondOwner <- store.resolveResource("attachment", s"chat-uuid/ask-$RID/${secondPath.last}")
        _ = assertEquals(anonymous.get.status, Status.Forbidden)
        _ = assertEquals(chatOnly.get.status, Status.Forbidden)
        _ = assertEquals(first.get.status, Status.Ok)
        _ = assertEquals(second.get.status, Status.Ok)
        _ = assertEquals(firstOwner, Some("account-A"))
        _ = assertEquals(secondOwner, Some("account-B"))
        _ = assertEquals(os.read(firstPath), "first")
        _ = assertEquals(os.read(secondPath), "second")
        _ = assert(ResourceKey.from(firstPath.last).isRight)
        _ = assertEquals(
          firstJson.hcursor.get[String]("sha256").toOption,
          Some(
            java.security.MessageDigest
              .getInstance("SHA-256")
              .digest("first".getBytes("UTF-8"))
              .map(b => f"${b & 0xff}%02x")
              .mkString
          )
        )
      yield ()).unsafeRunSync()
    finally
      system.stopAll.unsafeRunSync()
      PathUtil.setDataRoot(original)
      os.remove.all(tmp)
  }

  // ── 上限尺单一数值权威（双向同源防口径漂移）────────────────────────────

  test("MaxBytes 与工具出向面同值常量（100MB 单一数值权威）") {
    assertEquals(AskUserAttachmentRoutes.MaxBytes, AskUserQuestionTool.MaxAttachmentBytes)
    assertEquals(AskUserAttachmentRoutes.MaxBytes, 100L * 1024 * 1024)
  }

  test("MaxPerCard 与 AttachContract 同源（每卡 ≤9）") {
    assertEquals(AskUserAttachmentRoutes.MaxPerCard, AttachContract.MaxAttachmentsPerMessage)
    assertEquals(AskUserAttachmentRoutes.MaxPerCard, 9)
  }

  // ── 文件名清洗（设计稿 §3.2：去路径分隔符与控制字符，保留 unicode）──────

  test("sanitizeName 去路径分隔符与 ..，保留 unicode") {
    // 实现序：先分隔符→"_"，再 ".."→"_"（String.replace = 全量）——".."/分隔符
    // 双双失效，traversal 无从拼出。
    assertEquals(AskUserAttachmentRoutes.Store.sanitizeName("a/b/c.png"), "a_b_c.png")
    assertEquals(AskUserAttachmentRoutes.Store.sanitizeName("..\\evil.sh"), "__evil.sh")
    assertEquals(AskUserAttachmentRoutes.Store.sanitizeName(".."), "_")
    assertEquals(AskUserAttachmentRoutes.Store.sanitizeName("a..b.txt"), "a_b.txt")
    assertEquals(AskUserAttachmentRoutes.Store.sanitizeName("报告 v1.pdf"), "报告 v1.pdf")
    assertEquals(AskUserAttachmentRoutes.Store.sanitizeName("\u0007bell.txt"), "bell.txt")
  }

  test("sanitizeName 纯分隔符输入 ⇒ 全下划线（非 file）；全空白 ⇒ \"file\"") {
    assertEquals(AskUserAttachmentRoutes.Store.sanitizeName("///"), "___")
    assertEquals(AskUserAttachmentRoutes.Store.sanitizeName("   "), "file")
    assertEquals(AskUserAttachmentRoutes.Store.fileNameFor(3, "___"), "3-___")
  }

  test("storage key accepts Unicode screenshot names without exposing paths") {
    val sha = "a" * 64
    val screenshot = AskUserAttachmentRoutes.Store.storageFileName(1, "截屏 11.24.jpg", sha)
    assertEquals(screenshot, s"1-$sha")
    assert(ResourceKey.from(screenshot).isRight)
    assertEquals(AskUserAttachmentRoutes.Store.storageFileName(2, "photo.jpg", sha), "2-photo.jpg")
    assert(ResourceKey.from(AskUserAttachmentRoutes.Store.storageFileName(3, "x" * 300, sha)).isRight)
  }

  test("dirName 单一拼接点：ask-<requestId>") {
    assertEquals(AskUserAttachmentRoutes.Store.dirName(RID), s"ask-$RID")
  }

  // ── 纯闸（顺序即路由实现序）────────────────────────────────────────────

  test("countGate：满 9 ⇒ Left(TOO_MANY)；8 ⇒ Right") {
    val full = AskUserAttachmentRoutes.CardEntry(9, 0, Map.empty)
    val ok = AskUserAttachmentRoutes.CardEntry(8, 0, Map.empty)
    assertEquals(AskUserAttachmentRoutes.countGate(full), Left("ASKUSER_ATTACH_TOO_MANY"))
    assertEquals(AskUserAttachmentRoutes.countGate(ok), Right(()))
  }

  test("concurrencyGate：3 并发在飞 ⇒ Left(BUSY)；2 ⇒ Right") {
    val busy = AskUserAttachmentRoutes.CardEntry(0, 3, Map.empty)
    val ok = AskUserAttachmentRoutes.CardEntry(0, 2, Map.empty)
    assertEquals(AskUserAttachmentRoutes.concurrencyGate(busy), Left("ASKUSER_ATTACH_BUSY"))
    assertEquals(AskUserAttachmentRoutes.concurrencyGate(ok), Right(()))
  }

  test("sizeGate：恰在限额（含）⇒ Right；超 1 字节 ⇒ Left(TOO_LARGE)") {
    assertEquals(AskUserAttachmentRoutes.sizeGate(AskUserAttachmentRoutes.MaxBytes), Right(()))
    assertEquals(
      AskUserAttachmentRoutes.sizeGate(AskUserAttachmentRoutes.MaxBytes + 1),
      Left("ASKUSER_ATTACH_TOO_LARGE")
    )
  }

  test("accept：count 恒增（去重也计数防刷）；sha 索引记录新落盘件") {
    val e0 = AskUserAttachmentRoutes.CardEntry(0, 0, Map.empty)
    val rec = AskUserAttachmentRoutes.Rec("/uploads/s/ask-r/1-a.png", 1, 10L, "image/png", "sha-a")
    val e1 = AskUserAttachmentRoutes.accept(e0, "sha-a", rec)
    assertEquals(e1.count, 1)
    assertEquals(e1.files.get("sha-a").map(_.path), Some(rec.path))
    // 去重再受理（同一 sha 指向既有 path）：count 照加，索引不换。
    val e2 = AskUserAttachmentRoutes.accept(e1, "sha-a", rec)
    assertEquals(e2.count, 2)
    assertEquals(e2.files.size, 1)
  }

  // ── 出向记录行（上传响应 / .ui.json / 前端 chips 同一形状族）────────────

  test("recJson：id=att-<rid>-<seq>，kind 按 mime 分 image/file") {
    val rec = AskUserAttachmentRoutes.Rec("/x/1-a.png", 1, 10L, "image/png", "sha-a")
    val j = AskUserAttachmentRoutes.Store.recJson(RID, rec, "a.png")
    assertEquals(j.hcursor.get[String]("id").toOption, Some(s"att-$RID-1"))
    assertEquals(j.hcursor.get[String]("kind").toOption, Some("image"))
    assertEquals(j.hcursor.get[String]("path").toOption, Some(rec.path))
    val j2 = AskUserAttachmentRoutes.Store.recJson(
      RID,
      rec.copy(mime = "application/pdf"),
      "a.pdf"
    )
    assertEquals(j2.hcursor.get[String]("kind").toOption, Some("file"))
  }

  // ── 惰性孤儿清扫（真盘：换临时 dataRoot）────────────────────────────────

  /** 换临时根跑判据（先例 ReloadStaleSessionModelSpec：存 original，guarantee 复位）。 */
  private def withTempRoot(test: os.Path => IO[Unit]): Unit =
    val tmp = Files.createTempDirectory("nebflow-askattach-test")
    val root = os.Path(tmp)
    val original = PathUtil.dataRoot
    PathUtil.setDataRoot(root)
    try test(root).unsafeRunSync()
    finally
      PathUtil.setDataRoot(original)
      os.remove.all(root)

  test("markAnswered 落标记；sweepOrphans 保留有标记目录、清掉无标记陈旧目录") {
    withTempRoot { root =>
      IO {
        val sid = "sweep-sid"
        val dirA = root / "uploads" / sid / s"ask-$RID-a" // 已作答：有标记 ⇒ 留
        val dirB = root / "uploads" / sid / s"ask-$RID-b" // 孤儿：陈旧无标记 ⇒ 清
        val dirC = root / "uploads" / sid / s"ask-$RID-c" // 新鲜无标记 ⇒ 留（24h 内）
        val dirD = root / "uploads" / sid / "not-ask" // 非 ask- 目录 ⇒ 永不触碰
        List(dirA, dirB, dirC, dirD).foreach(d => os.makeDir.all(d))
        os.write.over(dirA / "1-photo.png", Array[Byte](1))
        os.write.over(dirB / "1-note.txt", Array[Byte](2))
        os.write.over(dirD / "keeper.txt", Array[Byte](3))
        // 陈旧化：把 A/B 的 mtime 拨回 25h 前（A 有标记，陈旧与否无关紧要——同拨保险）。
        val stale = System.currentTimeMillis() - (25L * 60 * 60 * 1000)
        os.write.over(dirA / AskUserAttachmentRoutes.AnsweredMarker, Array.emptyByteArray)
        List(dirA, dirB).foreach(d => os.mtime.set(d, stale))

        val removed = AskUserAttachmentRoutes.sweepOrphans().timeout(10.seconds).unsafeRunSync()
        assertEquals(removed, 1, "只清 B（无标记且陈旧）")
        assert(os.isDir(dirA), "已作答卡目录带 .answered 标记 ⇒ 永久保留")
        assert(os.exists(dirA / "1-photo.png"))
        assert(os.isDir(dirC), "新鲜目录 24h 内 ⇒ 留")
        assert(os.isDir(dirD), "非 ask- 目录 ⇒ 留")
        assert(!os.exists(dirB))
      }
    }
  }

  test("sweepOrphans：无 uploads 基座 ⇒ 0 且不抛") {
    withTempRoot { root =>
      IO {
        assertEquals(AskUserAttachmentRoutes.sweepOrphans().unsafeRunSync(), 0)
        assert(!os.exists(root / "uploads"))
      }
    }
  }
end AskUserAttachmentRoutesSpec
