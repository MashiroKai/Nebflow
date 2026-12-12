package nebflow.core.tools

import cats.effect.IO
import io.circe.Json
import munit.CatsEffectSuite
import nebflow.actor.AgentDef
import nebflow.core.ask.AskSessions

import scala.collection.mutable.ListBuffer

/* ═══════════════════════════════════════════════════════════════════════════
 * 转交通道统一批（作者 2026-12-12 裁定）· ask → Bot 链路的端到端红面
 *
 * 作者裁定：ask 会话的交办**只有一条通道** —— HandoffToBotTool / HandoffToBotPort
 * （工具面 = HandoffToBot 与等价的 SendMessage(to="bot:...")）。旧的 ask 专属转交
 * 工具与第二条投递原语已删除，本 spec 因此不再驱动它们，改为驱动统一通道：
 *
 *   ① SendMessage(to="bot:<…>") 的引擎内实体 = `executeHandoffByQuery`（FriendMessageTool
 *      的 bot: 分支逐字调用它）⇒ 受控 BotStore / 项目绑定替身；
 *   ② 投递面替身 = `HandoffToBotPort`（真实实现在 WebSocketRoutes.installHandoffToBotFace）；
 *   ③ 回执面 = `handoffReceipt` WS 帧（工具侧单点发出），候选 = 同一帧族
 *      `receipt.status="selection_required"`。
 *
 * 断言链：结构化请求在 taskTitle/taskDetail 里 → 目标 Bot 会话确实收到 → 回执帧可见
 * → 越界逐条显式拒、不挂死、不静默。
 * ═══════════════════════════════════════════════════════════════════════════ */
final class AskHandoffChainSpec extends CatsEffectSuite:

  private def ctxFor(sid: String, root: String, frames: ListBuffer[Json]): ToolContext =
    ToolContext(
      projectRoot = root,
      sessionId = Some(sid),
      agentDef = Some(AgentDef(name = "ask", description = "", tools = Nil, category = "standalone")),
      wsSend = Some(json => IO { frames += json; () })
    )

  private def mkBot(
    store: nebflow.core.BotStore,
    name: String,
    intro: String,
    isDefault: Boolean = false
  ): nebflow.core.BotRecord =
    store
      .create(name = name, intro = intro, isDefault = isDefault)
      .unsafeRunSync()
      .fold(err => throw new RuntimeException(s"bot create failed ($name): $err"), identity)

  private val taskTitle = "把 notes.md 与 other.md 合并成 README 并跑构建"

  private val taskDetail =
    "· 做什么：把 notes.md 与 other.md 合并成一份 README，并跑一次构建\n" +
      "· 涉及路径：documents/notes.md, documents/other.md\n" +
      "· 为什么需要目标会话：跨文件 + 需要跑构建命令（本会话只读）\n" +
      "· 期望产出：合并后的 README + 构建结果"

  test("H1 ask 会话经统一通道投递：显式目标送达，结构化请求与 handoffReceipt 回执齐备") {
    val tmp = os.temp.dir(prefix = "ask-handoff-chain-")
    val askRoot = tmp / "ask-root"
    val delivered = ListBuffer.empty[nebflow.core.HandoffToBotPort.Request]
    val frames = ListBuffer.empty[Json]
    nebflow.core.HandoffToBotPort.install(req => IO { delivered += req; Right(s"delivered to ${req.targetSessionId}") })
    val store = new nebflow.core.BotStore(tmp / "bots.json")
    val bot = mkBot(store, "Alpha", "代码实施")
    val sid = "ask-1a2b3c4d"
    val ctx = ctxFor(sid, askRoot.toString, frames)
    // 清理必须挂在执行态上（`try/finally` 的 finally 会在 IO 构造后就跑 = 端口先被清空）
    val run =
      for
        res <- HandoffToBotTool.executeHandoffByQuery(
          query = "Alpha",
          taskTitle = taskTitle,
          taskDetail = taskDetail,
          contextRefs = List(Json.fromString("documents/notes.md")),
          ctx = ctx,
          botStoreOverride = Some(store)
        )
        _ <- IO {
          assert(res.isRight, clue(res))
          // ② 目标 Bot 会话确实收到（Face 投递留档）；来源会话 = 发起它的 ask 会话
          assertEquals(delivered.length, 1, "exactly one handoff must reach the target Bot")
          val req = delivered.head
          assertEquals(req.sourceSessionId, sid)
          assertEquals(req.targetBotId, bot.id)
          assertEquals(req.targetSessionId, bot.sessionId)
          // ① 结构化请求四件在请求里（人读面 = 机器可读面）
          assertEquals(req.taskTitle, taskTitle)
          assert(req.taskDetail.contains("涉及路径"), req.taskDetail)
          assert(req.taskDetail.contains("期望产出"), req.taskDetail)
          assertEquals(req.contextRefs.map(_.asString.getOrElse("")), List("documents/notes.md"))
          // ③ 回执帧（UI 可见面）：handoffReceipt + 目标 Bot 名 + 续聊地址（replyTo = 发起会话）
          assertEquals(frames.length, 1, "the channel must push the receipt frame (no silent handoff)")
          val frame = frames.head
          assertEquals(frame.hcursor.downField("type").as[String].toOption, Some("handoffReceipt"))
          assertEquals(frame.hcursor.downField("sessionId").as[String].toOption, Some(sid))
          val receipt = frame.hcursor.downField("receipt")
          assertEquals(receipt.downField("targetName").as[String].toOption, Some("Alpha"))
          assertEquals(receipt.downField("botSessionId").as[String].toOption, Some(bot.sessionId))
          assertEquals(receipt.downField("replyTo").as[String].toOption, Some(sid))
        }
      yield ()
    run.guarantee(IO(nebflow.core.HandoffToBotPort.clear()))
  }

  test("H2 项目无绑定 Bot：候选 = 全部 Bot（含 default）由用户点选，绝不回落 default Bot") {
    val tmp = os.temp.dir(prefix = "ask-handoff-zero-")
    val delivered = ListBuffer.empty[nebflow.core.HandoffToBotPort.Request]
    val frames = ListBuffer.empty[Json]
    nebflow.core.HandoffToBotPort.install(req => IO { delivered += req; Right("delivered") })
    val store = new nebflow.core.BotStore(tmp / "bots.json")
    mkBot(store, "Alpha", "代码实施", isDefault = true)
    mkBot(store, "Beta", "部署")
    val ctx = ctxFor("ask-1a2b3c50", tmp.toString, frames)
    val run =
      for
        res <- HandoffToBotTool.executeHandoff(
          targetBotId = None,
          targetBotName = None,
          taskTitle = taskTitle,
          taskDetail = taskDetail,
          contextRefs = Nil,
          ctx = ctx,
          botStoreOverride = Some(store),
          projectBotsOverride = Some(IO.pure(AskSessions.ProjectBotResolution(Some("stand"), Nil)))
        )
        _ <- IO {
          assert(res.isRight, clue(res))
          assertEquals(delivered.length, 0, "0 个绑定不得直接投递（不回落 default Bot）")
          val json = io.circe.parser.parse(res.toOption.get).toOption.get
          assertEquals(json.hcursor.downField("status").as[String].toOption, Some("selection_required"))
          val candidates = json.hcursor.downField("availableBots").as[List[Json]].toOption.getOrElse(Nil)
          assertEquals(
            candidates.flatMap(_.hcursor.get[String]("name").toOption).sorted,
            List("Alpha", "Beta"),
            "无绑定时候选必须 = 全部 Bot"
          )
          assertEquals(frames.length, 1, "候选面同样走 handoffReceipt 帧")
          assertEquals(
            frames.head.hcursor.downField("receipt").downField("status").as[String].toOption,
            Some("selection_required")
          )
        }
      yield ()
    run.guarantee(IO(nebflow.core.HandoffToBotPort.clear()))
  }

  test("H3 越界/不可用一律显式拒，不挂死、不静默、不推回执帧") {
    val frames = ListBuffer.empty[Json]
    val tmp = os.temp.dir(prefix = "ask-handoff-deny-")
    val store = new nebflow.core.BotStore(tmp / "bots.json")
    val bot = mkBot(store, "Alpha", "代码实施")
    // 端口未注册 = fail-closed（转交不可用是显式错误）
    nebflow.core.HandoffToBotPort.clear()
    val ctx = ctxFor("ask-1a2b3c60", tmp.toString, frames)
    for
      plain <- HandoffToBotTool.call(
        io.circe.JsonObject(
          "taskTitle" -> Json.fromString(taskTitle),
          "taskDetail" -> Json.fromString(taskDetail)
        ),
        // 越界会话 = 后台 agent 前缀（主会话/ask 会话都在授权面内，不能用作反例）
        ctxFor("delegate-12345678", tmp.toString, frames)
      )
      // 空白标题/正文 = 工具入口就拒（入口按 trim 后的值判，引擎内不再兜第二遍）
      emptyTitle <- HandoffToBotTool.call(
        io.circe.JsonObject(
          "taskTitle" -> Json.fromString("  "),
          "taskDetail" -> Json.fromString(taskDetail)
        ),
        ctx
      )
      emptyDetail <- HandoffToBotTool.call(
        io.circe.JsonObject(
          "taskTitle" -> Json.fromString(taskTitle),
          "taskDetail" -> Json.fromString("   ")
        ),
        ctx
      )
      unknown <- HandoffToBotTool.executeHandoffByQuery("NoSuchBot", taskTitle, taskDetail, Nil, ctx, Some(store))
      uninstalled <- HandoffToBotTool.executeHandoff(Some(bot.id), None, taskTitle, taskDetail, Nil, ctx, Some(store))
      _ <- IO {
        assert(plain.left.exists(_.message.contains("HANDOFF_TO_BOT_FORBIDDEN")), clue(plain))
        assert(emptyTitle.left.exists(_.message.contains("INVALID_TASK_TITLE")), clue(emptyTitle))
        assert(emptyDetail.left.exists(_.message.contains("INVALID_TASK_DETAIL")), clue(emptyDetail))
        assert(unknown.left.exists(_.message.contains("TARGET_BOT_NOT_FOUND")), clue(unknown))
        assert(uninstalled.left.exists(_.message.contains("not installed")), clue(uninstalled))
        assertEquals(frames.length, 0, "a refused handoff must not push a receipt frame")
      }
    yield ()
  }

end AskHandoffChainSpec
