package nebflow.core.ask

import cats.effect.IO
import io.circe.Json
import munit.CatsEffectSuite
import nebflow.core.tools.{GitVizGraphTool, GitVizHandoffTool, ToolContext}

import java.nio.file.Files

/* ═══════════════════════════════════════════════════════════════════════════
 * 分支管理问答批（gitviz，2026-11-19 第二轮）· 硬约束红面
 *
 * 作者令（逐字）：「这个是专门设计的分支管理问答 agent，它也是像 canvas ask 一样只
 * 问答，做事就转发给主会话」+「这个 agent 没有任何 git 写能力 —— 数据面沿用只读子
 * 命令白名单」+「两个入口收敛到同一个出口（不许两条各写一套）」。
 *
 * 本 spec 把四条**能机器判的**硬约束钉死（其余靠编译与闸）：
 *   G1 GitViz 专属图查询与交办能力；普通工具授权由会话装配链测试。
 *   G2 会话身份：`ask-gv-` 落在 `ask-` 族内（既有拦截面/回执帧照旧命中），且 id 形状闸
 *      只放行 8..16 hex。
 *   G3 绑定域：kind=gitviz 的绑定跨重启复现（persist → 新 registry 载入后仍是 gitviz），
 *      存量 index.json（无 kind 字段）读回来仍是 file（不破坏旧语义）。
 *   G4 交办出口（转交通道统一批 2026-12-12 重写）：`gitviz_handoff` 经**唯一通道**
 *      `HandoffToBotPort.deliver` 投递；git 四件 + 备注 + 入口来源序列化进 taskDetail；
 *      目标判定矩阵 = 显式 id / 项目 1:1 自动 / 0 绑全部候选 / 多绑候选（绝不回落
 *      default Bot），回执帧一律 `handoffReceipt`。
 * ═══════════════════════════════════════════════════════════════════════════ */
final class GitVizAskScopeSpec extends CatsEffectSuite:

  // ── G1 工具面 ────────────────────────────────────────────────────────────
  test("G1 gitviz 保留图查询与交办专属能力") {
    assert(AskSessions.AskExclusiveTools.contains("gitviz_graph"))
    assert(AskSessions.AskExclusiveTools.contains("gitviz_handoff"))
  }

  test("G1b gitviz_graph 对非 gitviz 会话 fail-closed（工具内侧身份闸）") {
    val root = Files.createTempDirectory("gitviz-gate").toFile
    val ctx = ToolContext(
      projectRoot = root.getAbsolutePath,
      sessionId = Some("ask-0123abcd"), // 文件 ask 会话（不是 ask-gv-）
      agentDef = None,
      wsSend = None
    )
    GitVizGraphTool.call(io.circe.JsonObject.empty, ctx).map { res =>
      assert(res.isLeft, "文件 ask 会话不得使用 gitviz_graph")
      assert(res.left.exists(_.message.contains("GITVIZ_FORBIDDEN")), s"错误码必须可读: $res")
    }
  }

  // ── G2 会话身份 ──────────────────────────────────────────────────────────
  test("G2 ask-gv- 落在 ask- 族内，且 id 形状闸只放行 8..16 hex") {
    val sid = AskSessions.gitVizSessionIdFor("stand")
    assert(sid.startsWith("ask-gv-"), sid)
    assert(AskSessions.isAskSession(sid), "必须同时命中既有 ask 判据（拦截面/回执帧靠它）")
    assert(AskSessions.isGitVizSession(sid))
    assert(AskSessions.isGitVizSessionIdShape(sid), s"后端派生的 id 必须自身合法: $sid")
    assert(!AskSessions.isGitVizSessionIdShape("ask-gv-XYZ"), "非 hex 必须拒")
    assert(!AskSessions.isGitVizSessionIdShape("ask-gv-abc"), "短于 8 必须拒")
    assert(!AskSessions.isGitVizSession("ask-0123abcd"), "文件 ask 会话不得被判成 gitviz")
  }

  // ── G3 绑定域跨重启复现 ──────────────────────────────────────────────────
  test("G3 kind=gitviz 的绑定落盘后重载仍是 gitviz；存量无 kind 字段读回 file") {
    val dataRoot = os.Path(Files.createTempDirectory("gitviz-bind").toFile)
    val repo = os.Path(Files.createTempDirectory("gitviz-repo").toFile)
    val sid = AskSessions.gitVizSessionIdFor("stand")
    val reg = new AskSessionRegistry(dataRoot)
    for
      b <- reg.bind(repo.toString, "stand", explicitId = sid, kind = AskBinding.KindGitViz)
      _ = assert(b.id == sid, s"显式 id 必须被采用: ${b.id}")
      _ = assert(b.isGitViz)
      // 重启面：新 registry 从同一 dataRoot 载入
      reloaded <- new AskSessionRegistry(dataRoot).byId(sid)
      _ = assert(reloaded.exists(_.isGitViz), "跨重启必须仍是 gitviz 域")
      _ = assert(reloaded.exists(_.fileName == "stand"))
      // 存量兼容：手工写一条无 kind 的旧记录
      legacy = dataRoot / "ask" / "index.json"
      _ <- IO.blocking {
        os.write.over(
          legacy,
          """{"bindings":[{"id":"ask-deadbeef","file":"/tmp/a.md","fileName":"a.md","createdAt":1,"mainSessionId":""}]}""",
          createFolders = true
        )
      }
      old <- new AskSessionRegistry(dataRoot).byId("ask-deadbeef")
      _ = assert(old.exists(!_.isGitViz), "无 kind 字段的存量记录必须读回 file 域")
      _ = assertEquals(old.flatMap(_.device), None)
    yield ()
    end for
  }

  test("绑定身份区分本机和远端并拒绝显式 ID 冲突") {
    val root = os.Path(Files.createTempDirectory("ask-device-bind").toFile)
    val registry = new AskSessionRegistry(root)
    for
      local <- registry.bind("/tmp/a.md", "a.md")
      remote <- registry.bind("/tmp/a.md", "a.md", device = Some("peer"))
      _ = assertEquals(local.id, "ask-15f9566a")
      _ = assertNotEquals(local.id, remote.id)
      loaded <- new AskSessionRegistry(root).byId(remote.id)
      _ = assertEquals(loaded.flatMap(_.device), Some("peer"))
      conflict <- registry.bind("/tmp/other.md", "other.md", explicitId = local.id).attempt
      _ = assert(conflict.isLeft)
      conflictDevice <- registry.bind("/tmp/a.md", "a.md", explicitId = local.id, device = Some("peer")).attempt
      _ = assert(conflictDevice.isLeft)
      unchanged <- registry.byId(local.id)
      _ = assertEquals(unchanged, Some(local))
    yield ()
  }

  // ── G4 交办出口（转交通道统一批 2026-12-12：HandoffToBotPort 唯一通道）──────
  /** 受控 Bot 名册件（Either 面收口；b1 标 default = 用来验证「不回落 default Bot」）。 */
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

  private def gitvizCtx(
    sid: String,
    repoRoot: String,
    frames: scala.collection.mutable.ListBuffer[Json]
  ): ToolContext =
    ToolContext(
      projectRoot = repoRoot,
      sessionId = Some(sid),
      agentDef = Some(nebflow.actor.AgentDef(name = "ask", description = "", tools = Nil, category = "standalone")),
      wsSend = Some(json => IO { frames += json; () })
    )

  private def gitvizInput(extra: (String, Json)*): io.circe.JsonObject =
    io.circe.JsonObject.fromIterable(
      List(
        "branches" -> io.circe.Json.arr(io.circe.Json.fromString("feat/a"), io.circe.Json.fromString("feat/b")),
        "target" -> io.circe.Json.fromString("feat/base"),
        "intent" -> io.circe.Json.fromString("merge"),
        "reason" -> io.circe.Json.fromString("分支管理问答只读，写操作唯一执行者 = 主会话"),
        "notes" -> io.circe.Json.arr(io.circe.Json.fromString("feat/a 先预演 merge-tree"))
      ) ++ extra.toList
    )

  /**
   * 交办目标判定矩阵（作者裁定④ + ②③）：显式 id → 项目绑定 1:1 → 0/多绑定候选点选。
   * 全部断言落在**唯一通道** HandoffToBotPort.deliver 上（Face 替身留档）+ handoffReceipt
   * 帧（回执面单点），并核对 git 四件已经序列化进 taskDetail。
   */
  test("G4 gitviz_handoff 经 HandoffToBotPort 投递：显式 id / 1:1 自动 / 0 绑全部候选 / 多绑候选，绝不回落 default Bot") {
    val tmpRoot = os.temp.dir(prefix = "gitviz-handoff-ask-")
    val repo = os.Path(Files.createTempDirectory("gitviz-handoff-repo-").toFile)
    val sid = AskSessions.gitVizSessionIdFor("stand")
    val registry = new AskSessionRegistry(tmpRoot)
    val delivered = scala.collection.mutable.ListBuffer.empty[nebflow.core.HandoffToBotPort.Request]
    val frames = scala.collection.mutable.ListBuffer.empty[Json]
    AskGatewayServices.install(AskServices(registry, new NullSources, new AskPromptCache))
    nebflow.core.HandoffToBotPort.install(req => IO { delivered += req; Right("delivered") })
    // 清理必须挂在执行态上：`try/finally` 的 finally 在 IO 构造后即跑 ⇒ 服务与端口先被清空
    val botRoot = os.Path(Files.createTempDirectory("gitviz-handoff-store-").toFile)
    val store = new nebflow.core.BotStore(botRoot / "bots.json")
    val b1 = mkBot(store, "Alpha", "代码实施", isDefault = true)
    val b2 = mkBot(store, "Beta", "部署")
    val bind: IO[Unit] = registry.bind(repo.toString, "stand", explicitId = sid, kind = AskBinding.KindGitViz).void
    val resolveOne = IO.pure(AskSessions.ProjectBotResolution(Some("stand"), List(b2)))
    val resolveMany = IO.pure(AskSessions.ProjectBotResolution(Some("stand"), List(b1, b2)))
    val resolveNone = IO.pure(AskSessions.ProjectBotResolution(Some("stand"), Nil))
    val run =
      for
        _ <- bind
        // ① 显式 id：直接送达（与项目绑定无关）
        explicit <- GitVizHandoffTool
          .callWith(
            gitvizInput("targetBotId" -> Json.fromString(b2.id)),
            gitvizCtx(sid, repo.toString, frames),
            Some(store),
            Some(resolveMany)
          )
        // ② 项目恰绑 1 个 ⇒ 自动送达该 Bot
        auto <- GitVizHandoffTool
          .callWith(gitvizInput(), gitvizCtx(sid, repo.toString, frames), Some(store), Some(resolveOne))
        // ③ 0 个绑定 ⇒ 候选 = 全部 Bot（不回落 default Bot）
        zero <- GitVizHandoffTool
          .callWith(gitvizInput(), gitvizCtx(sid, repo.toString, frames), Some(store), Some(resolveNone))
        // ④ 多个绑定 ⇒ 候选 = 绑定的那几个
        multi <- GitVizHandoffTool
          .callWith(gitvizInput(), gitvizCtx(sid, repo.toString, frames), Some(store), Some(resolveMany))
      yield (explicit, auto, zero, multi)

    run
      .map { case (explicit, auto, zero, multi) =>
        // ① 显式
        assert(explicit.isRight, clue(explicit))
        assertEquals(delivered.toList.head.targetBotId, b2.id)
        // ④ git 四件 + 备注 + 来源已序列化进 taskDetail（人读面 = 机器可读面同一份）
        val req = delivered.toList.head
        assert(req.taskTitle.contains("feat/a") && req.taskTitle.contains("feat/base"), req.taskTitle)
        List(
          "分支清单：feat/a、feat/b",
          "目标线：feat/base",
          "意图：merge",
          "入口来源：ask",
          "逐项备注：feat/a 先预演 merge-tree",
          "只读面板产出，写操作唯一执行者"
        ).foreach { k =>
          assert(req.taskDetail.contains(k), s"taskDetail 必须携带 `$k`: ${req.taskDetail}")
        }
        // ② 1:1 自动送达（没有候选帧）
        assert(auto.isRight, clue(auto))
        assertEquals(delivered.toList(1).targetBotId, b2.id)
        // ③ 0 绑定 ⇒ 候选 = 全部 Bot（含 default），绝不自动选 default
        assert(zero.isRight, clue(zero))
        assertEquals(delivered.length, 2, "0 绑定不得直接投递")
        val zeroJson = io.circe.parser.parse(zero.toOption.get).toOption.get
        assertEquals(zeroJson.hcursor.downField("status").as[String].toOption, Some("selection_required"))
        assertEquals(
          zeroJson.hcursor.downField("availableBots").as[List[Json]].toOption.map(_.size),
          Some(2),
          "无绑定时候选必须 = 全部 Bot"
        )
        // ④ 多绑定 ⇒ 候选 = 绑定的那些（同一状态帧）
        val multiJson = io.circe.parser.parse(multi.toOption.get).toOption.get
        assertEquals(multiJson.hcursor.downField("status").as[String].toOption, Some("selection_required"))
        assertEquals(multiJson.hcursor.downField("availableBots").as[List[Json]].toOption.map(_.size), Some(2))
        assertEquals(delivered.length, 2, "多绑定也不得直接投递")
        // 回执面单点 = handoffReceipt：四次调用四条帧，其中两条是候选面
        val allFrames = frames.toList
        assertEquals(allFrames.length, 4, allFrames.map(_.noSpaces).mkString("\n"))
        assert(
          allFrames.forall(_.hcursor.downField("type").as[String].toOption.contains("handoffReceipt")),
          allFrames.map(_.noSpaces).mkString("\n")
        )
        assert(
          allFrames.forall(_.hcursor.downField("sessionId").as[String].toOption.contains(sid)),
          "回执帧必须落在发起会话上（前端一处消费）"
        )
        val selectionFrames = allFrames.filter(
          _.hcursor.downField("receipt").downField("status").as[String].toOption.contains("selection_required")
        )
        assertEquals(selectionFrames.length, 2, "0 绑定 / 多绑定各一条候选帧")
        assertEquals(
          allFrames.count(_.hcursor.downField("receipt").downField("botId").focus.isDefined),
          2,
          "两条送达帧必须携带目标 Bot（receipt.botId）"
        )
      }
      .guarantee(IO { AskGatewayServices.uninstall(); nebflow.core.HandoffToBotPort.clear() })
  }

  test("G4b gitviz_handoff 身份闸：非 gitviz 会话 / 无绑定时显式拒，不投递") {
    val delivered = scala.collection.mutable.ListBuffer.empty[nebflow.core.HandoffToBotPort.Request]
    val emptyRoot = os.temp.dir(prefix = "gitviz-gate-ask-")
    AskGatewayServices.install(AskServices(new AskSessionRegistry(emptyRoot), new NullSources, new AskPromptCache))
    nebflow.core.HandoffToBotPort.install(req => IO { delivered += req; Right("ok") })
    val frames = scala.collection.mutable.ListBuffer.empty[Json]
    val plain = gitvizCtx("ask-0123abcd", os.pwd.toString, frames)
    val gitvizNoBinding = gitvizCtx(AskSessions.gitVizSessionIdFor("nope"), os.pwd.toString, frames)
    val run =
      for
        notGv <- GitVizHandoffTool.callWith(gitvizInput(), plain)
        noBind <- GitVizHandoffTool.callWith(gitvizInput(), gitvizNoBinding)
        _ <- IO {
          assert(notGv.left.exists(_.message.contains("GITVIZ_HANDOFF_FORBIDDEN")), clue(notGv))
          assert(noBind.left.exists(_.message.contains("GITVIZ_HANDOFF_NO_BINDING")), clue(noBind))
          assertEquals(delivered.length, 0)
        }
      yield ()
    run.guarantee(IO { AskGatewayServices.uninstall(); nebflow.core.HandoffToBotPort.clear() })
  }

  /** 空检索源（身份/转交断言不依赖组装）。 */
  private final class NullSources extends AskContextSources:
    override def fileStat(absPath: String): IO[Option[(Long, Long)]] = IO.pure(None)
    override def fileText(absPath: String): IO[Option[(String, Long, Long)]] = IO.pure(None)
    override def graphNeighbors(absPath: String): IO[List[AskNeighbor]] = IO.pure(Nil)
    override def recallHits(query: String): IO[List[AskRecallHit]] = IO.pure(Nil)
    override def recallDbMtime: IO[Long] = IO.pure(0L)
    override def graphVersion: IO[String] = IO.pure("")

end GitVizAskScopeSpec
