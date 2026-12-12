package nebflow.core.tools

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import io.circe.*
import io.circe.parser.*
import io.circe.syntax.*
import nebflow.agent.AgentCore
import nebflow.core.*
import nebflow.core.ask.AskSessions
import nebflow.neblink.core.MessageSummary
import nebflow.neblink.social.SocialHistoryStore
import nebflow.shared.*
import nebflow.neblink.core.SenderBotIdentity

import java.lang.reflect.{InvocationHandler, Method, Proxy}

final class SocialReadToolSpec extends munit.FunSuite:

  private def withTempDir(prefix: String)(fn: os.Path => Unit): Unit =
    val dir = os.temp.dir(prefix = prefix)
    try fn(dir)
    finally os.remove.all(dir)

  private def mkRuntime(
    fs: Option[FriendServicePort] = None,
    ns: Option[NeblinkServicePort] = None,
    dbx: Option[DropboxServicePort[?]] = None
  ): AgentRuntimePort =
    Proxy
      .newProxyInstance(
        classOf[AgentRuntimePort].getClassLoader,
        Array(classOf[AgentRuntimePort]),
        new InvocationHandler:
          override def invoke(proxy: Any, method: Method, args: Array[AnyRef]): AnyRef =
            method.getName match
              case "friendService" => fs
              case "neblinkService" => ns
              case "dropboxService" => dbx
              case _ => null
      )
      .asInstanceOf[AgentRuntimePort]

  private def mkFriendService(store: SocialHistoryStore, remarks: Map[String, String]): FriendServicePort =
    new FriendServicePort:
      override def searchUser(q: String): IO[Either[String, Json]] = IO.pure(Right(Json.Null))
      override def sendAsAgent(
        friendUserId: String,
        body: String,
        attachments: List[os.Path],
        senderBot: Option[SenderBotIdentity]
      ): IO[Either[String, String]] =
        IO.pure(Right("ok"))
      override def refreshFriends(): IO[FriendListResponse] = IO.pure(FriendListResponse(Nil, Nil, Nil))
      override def listGroups: IO[Either[String, List[GroupSummary]]] = IO.pure(Right(Nil))
      override def sendGroupAsAgent(
        groupId: String,
        body: String,
        senderBot: Option[SenderBotIdentity]
      ): IO[Either[String, String]] = IO.pure(Right("ok"))
      override def listFriends: IO[Either[String, FriendListResponse]] =
        IO.pure(Right(FriendListResponse(Nil, Nil, Nil)))

      override def listConversationEntries: IO[Either[String, List[SocialConversationEntry]]] =
        store.listOfflineConversations().map {
          case Left(err) => Left(err.message)
          case Right(convs) =>
            Right(convs.map { c =>
              val kind = c.kind
                .filter(SocialMessageLocator.ValidKinds.contains)
                .getOrElse(if c.conversationId.startsWith("grp-") then "group" else "friend")
              val r = remarks.get(c.friend.userId).filter(_.nonEmpty)
              val disp = r.orElse(Option(c.friend.displayName).filter(_.nonEmpty)).getOrElse(c.conversationId)
              SocialConversationEntry(
                conversationId = c.conversationId,
                kind = kind,
                displayName = disp,
                remark = r,
                peerId = c.friend.userId,
                unreadCount = c.unreadCount,
                lastMessageId = c.lastMessage.map(_.id),
                lastMessageAt = c.lastMessage.map(_.createdAt).getOrElse(0L),
                lastMessagePreview = c.lastMessage.map(_.body)
              )
            })
        }

      override def listMessagesWindow(
        conversationId: String,
        around: Option[Long],
        before: Option[Long],
        after: Option[Long],
        limit: Int
      ): IO[Either[String, SocialMessageWindow]] =
        store
          .listMessagesWindow(conversationId, around = around, before = before, after = after, limit = limit)
          .map(_.left.map(_.message))

      override def searchSocialByScope(
        query: String,
        scope: String,
        targetId: Option[String],
        targetName: Option[String]
      ): IO[Either[String, SocialSearchScanOutcome]] =
        store.searchMessages(query, scope = scope, targetId = targetId, targetName = None, limit = 100).map {
          case Left(err) => Left(err.message)
          case Right(hits) =>
            val enriched = hits.map { h =>
              val key = if h.peerId.nonEmpty then h.peerId else h.conversationId
              val remarked =
                remarks.get(key).orElse(remarks.get(h.conversationId)).filter(_.nonEmpty).getOrElse(h.sourceName)
              h.copy(sourceName = remarked)
            }
            val filtered = targetName match
              case None => enriched
              case Some(needle) =>
                val low = needle.toLowerCase
                enriched
                  .filter(h => h.sourceName.toLowerCase.contains(low) || h.conversationId.toLowerCase.contains(low))
            Right(SocialSearchScanOutcome(filtered, pages = 1, truncated = false, failed = false))
        }

  private def mkNeblinkService(peersList: List[PeerInfo]): NeblinkServicePort =
    new NeblinkServicePort:
      override def identity: IO[DeviceIdentityView] = IO.raiseError(new UnsupportedOperationException("unused"))
      override def peers: IO[List[PeerInfo]] = IO.pure(peersList)
      override def scanNow: IO[List[PeerInfo]] = IO.pure(peersList)
      override def addDataHandler(handler: Json => IO[Unit]): IO[Unit] = IO.unit
      override def sendData(deviceId: String, channel: String, payload: Json): IO[Boolean] = IO.pure(true)
      override def relayClientOpt: Option[NeblinkClientPort] = None
      override private[nebflow] def httpBackend: sttp.client4.SyncBackend = null
      override def relayTunnelOpt: Option[RelayTunnelPort] = None
      override def presenceServiceOpt: Option[PresenceServicePort] = None
      override def syncIntervalSec: IO[Int] = IO.pure(30)

  private def mkDropboxService(histories: Map[String, List[DropboxMessage]]): DropboxServicePort[Unit] =
    new DropboxServicePort[Unit]:
      override def sendText(deviceId: String, text: String, origin: String): IO[Boolean] = IO.pure(true)
      override def sendLocalFiles(
        deviceId: String,
        files: List[os.Path],
        targetDir: Option[String],
        transportOverride: Option[Unit],
        acceptWait: scala.concurrent.duration.FiniteDuration,
        uploadWait: scala.concurrent.duration.FiniteDuration,
        origin: String
      ): IO[Either[AttachContract.AttachError, List[LocalFileOutcome]]] = IO.pure(Right(Nil))
      override def getHistory(deviceId: String): IO[List[DropboxMessage]] =
        IO.pure(histories.getOrElse(deviceId, Nil))
      override def listDeviceIds: IO[List[String]] = IO.pure(histories.keys.toList.sorted)

  test("SocialRead is registered with PascalCase name and wired to Root and UserFacingOnlyTools"):
    assert(ToolRegistry.TOOL_MAP.contains("SocialRead"))
    assert(AgentCore.RootOrchestrationTools.contains("SocialRead"))
    assert(AskSessions.UserFacingOnlyTools.contains("SocialRead"))
    assert(AskSessions.TempSessionAllowedTools.contains("SocialRead"))
    assert(AskSessions.AllowedTools.contains("SocialRead"))

  test("SocialRead refuses delegate and subagent sessions"):
    val delegateCtx = ToolContext(projectRoot = "/tmp", sessionId = Some("delegate-12345678"))
    val subagentCtx = ToolContext(projectRoot = "/tmp", sessionId = Some("subagent-abcdef"))
    List(delegateCtx, subagentCtx).foreach { ctx =>
      val res = SocialReadTool.call(JsonObject("action" -> "list_conversations".asJson), ctx).unsafeRunSync()
      assert(res.isLeft)
      assert(res.left.toOption.exists(_.message.contains("SOCIAL_READ_FORBIDDEN")))
    }

  test(
    "SocialRead list_conversations, read_messages (keyset around/before/after + locator), search_messages, and audit log"
  ):
    withTempDir("social-read-spec-") { root =>
      val store = new SocialHistoryStore(() => root)
      val friendMsgs = (1L to 7L).map { i =>
        MessageSummary(
          id = i,
          senderId = if i % 2 == 0 then "u-alice" else "u-self",
          kind = "text",
          body = s"friend message #$i ${if i == 4 then "needle-alpha" else ""}".trim,
          createdAt = 1000L * i
        )
      }.toList
      val groupMsgs = List(
        MessageSummary(id = 10L, senderId = "u-bob", kind = "text", body = "group needle-alpha", createdAt = 9000L)
      )
      assert(store.upsertMessages("conv-alice", "friend", "u-alice", "Alice", friendMsgs).unsafeRunSync().isRight)
      assert(store.upsertMessages("grp-dev", "group", "grp-dev", "Dev Group", groupMsgs).unsafeRunSync().isRight)

      val devMsgs = List(
        DropboxMessage(msgId = "d-1", direction = "out", kind = "text", ts = 500L, text = "first device msg"),
        DropboxMessage(msgId = "d-2", direction = "in", kind = "text", ts = 1500L, text = "second device needle-alpha"),
        DropboxMessage(msgId = "d-3", direction = "out", kind = "text", ts = 2500L, text = "third device msg")
      )

      val fs = mkFriendService(store, Map("u-alice" -> "AliceRemark"))
      val ns = mkNeblinkService(
        List(
          PeerInfo(deviceId = "dev-win", deviceName = "WinPC", platform = "windows", address = "", deviceSecret = "")
        )
      )
      val dbx = mkDropboxService(Map("dev-win" -> devMsgs))
      val runtime = mkRuntime(Some(fs), Some(ns), Some(dbx))

      val ctx = ToolContext(
        projectRoot = root.toString,
        sessionId = Some("main-session-01"),
        sessionName = Some("bot-helper"),
        sharedResources = Some(runtime)
      )

      // 1. list_conversations
      val listRes = SocialReadTool
        .executeCall(JsonObject("action" -> "list_conversations".asJson), ctx, dataRootOverride = Some(root))
        .unsafeRunSync()
      assert(listRes.isRight, clue(listRes))
      val listJson = parse(listRes.toOption.get).toOption.get
      val convs = listJson.hcursor.downField("conversations").as[List[Json]].toOption.get
      assertEquals(convs.size, 3)
      val aliceConv = convs.find(_.hcursor.get[String]("conversationId").toOption.contains("conv-alice")).get
      assertEquals(aliceConv.hcursor.get[String]("displayName").toOption, Some("AliceRemark"))
      assertEquals(aliceConv.hcursor.get[String]("lastMessageLocator").toOption, Some("nfmsg://friend/conv-alice?m=7"))

      // 2. read_messages via nfmsg:// locator (around=4, limit=3 => 3,4,5)
      val readLocRes = SocialReadTool
        .executeCall(
          JsonObject(
            "action" -> "read_messages".asJson,
            "locator" -> "nfmsg://friend/conv-alice?m=4".asJson,
            "limit" -> 3.asJson
          ),
          ctx,
          dataRootOverride = Some(root)
        )
        .unsafeRunSync()
      assert(readLocRes.isRight, clue(readLocRes))
      val readLocJson = parse(readLocRes.toOption.get).toOption.get
      val locMsgs = readLocJson.hcursor.downField("messages").as[List[Json]].toOption.get
      assertEquals(locMsgs.map(_.hcursor.get[String]("messageId").toOption.get), List("3", "4", "5"))
      assertEquals(
        locMsgs.map(_.hcursor.get[String]("locator").toOption.get),
        List("nfmsg://friend/conv-alice?m=3", "nfmsg://friend/conv-alice?m=4", "nfmsg://friend/conv-alice?m=5")
      )
      assertEquals(readLocJson.hcursor.get[Boolean]("hasBefore").toOption, Some(true))
      assertEquals(readLocJson.hcursor.get[Boolean]("hasAfter").toOption, Some(true))

      // 3. read_messages before=3, limit=2 => 1,2
      val beforeRes = SocialReadTool
        .executeCall(
          JsonObject(
            "action" -> "read_messages".asJson,
            "conversationId" -> "conv-alice".asJson,
            "before" -> "3".asJson,
            "limit" -> 2.asJson
          ),
          ctx,
          dataRootOverride = Some(root)
        )
        .unsafeRunSync()
      assert(beforeRes.isRight, clue(beforeRes))
      val beforeJson = parse(beforeRes.toOption.get).toOption.get
      val beforeIds = beforeJson.hcursor
        .downField("messages")
        .as[List[Json]]
        .toOption
        .get
        .map(_.hcursor.get[String]("messageId").toOption.get)
      assertEquals(beforeIds, List("1", "2"))
      assertEquals(beforeJson.hcursor.get[Boolean]("hasBefore").toOption, Some(false))
      assertEquals(beforeJson.hcursor.get[Boolean]("hasAfter").toOption, Some(true))

      // 4. read_messages after=5, limit=5 => 6,7
      val afterRes = SocialReadTool
        .executeCall(
          JsonObject(
            "action" -> "read_messages".asJson,
            "conversationId" -> "conv-alice".asJson,
            "after" -> "5".asJson,
            "limit" -> 5.asJson
          ),
          ctx,
          dataRootOverride = Some(root)
        )
        .unsafeRunSync()
      assert(afterRes.isRight, clue(afterRes))
      val afterIds = parse(afterRes.toOption.get).toOption.get.hcursor
        .downField("messages")
        .as[List[Json]]
        .toOption
        .get
        .map(_.hcursor.get[String]("messageId").toOption.get)
      assertEquals(afterIds, List("6", "7"))

      // 5. read_messages on device locator
      val devReadRes = SocialReadTool
        .executeCall(
          JsonObject(
            "action" -> "read_messages".asJson,
            "locator" -> "nfmsg://device/dev-win?m=d-2".asJson,
            "limit" -> 3.asJson
          ),
          ctx,
          dataRootOverride = Some(root)
        )
        .unsafeRunSync()
      assert(devReadRes.isRight, clue(devReadRes))
      val devMsgsRead =
        parse(devReadRes.toOption.get).toOption.get.hcursor.downField("messages").as[List[Json]].toOption.get
      assertEquals(devMsgsRead.map(_.hcursor.get[String]("messageId").toOption.get), List("d-1", "d-2", "d-3"))

      // 6. search_messages across all (friend + group + device), verifying remark & locator
      val searchRes = SocialReadTool
        .executeCall(
          JsonObject(
            "action" -> "search_messages".asJson,
            "query" -> "needle-alpha".asJson
          ),
          ctx,
          dataRootOverride = Some(root)
        )
        .unsafeRunSync()
      assert(searchRes.isRight, clue(searchRes))
      val hits = parse(searchRes.toOption.get).toOption.get.hcursor.downField("results").as[List[Json]].toOption.get
      assertEquals(hits.size, 3)
      val friendHit = hits.find(_.hcursor.get[String]("kind").toOption.contains("friend")).get
      assertEquals(friendHit.hcursor.get[String]("displayName").toOption, Some("AliceRemark"))
      assertEquals(friendHit.hcursor.get[String]("locator").toOption, Some("nfmsg://friend/conv-alice?m=4"))

      // 7. Audit log verification
      val auditFile = SocialReadAudit.auditFile(Some(root))
      assert(os.exists(auditFile), "social-read-audit.jsonl must exist")
      val lines = os.read.lines(auditFile).filter(_.trim.nonEmpty).toList
      assertEquals(lines.size, 6)
      val parsedRows = lines.map(l => parse(l).toOption.get)
      assertEquals(
        parsedRows.map(_.hcursor.get[String]("action").toOption.get),
        List(
          "list_conversations",
          "read_messages",
          "read_messages",
          "read_messages",
          "read_messages",
          "search_messages"
        )
      )
      assert(parsedRows.forall(_.hcursor.get[String]("sessionId").toOption.contains("main-session-01")))
      assert(parsedRows.forall(_.hcursor.get[String]("botId").toOption.contains("bot-helper")))
      assert(parsedRows.forall(_.hcursor.get[String]("status").toOption.contains("ok")))
      assertEquals(parsedRows.last.hcursor.get[Int]("hitCount").toOption, Some(3))
      assertEquals(parsedRows.last.hcursor.get[String]("querySummary").toOption, Some("needle-alpha"))
    }
