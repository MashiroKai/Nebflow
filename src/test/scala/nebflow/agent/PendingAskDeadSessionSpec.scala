package nebflow.agent

import cats.effect.{IO, Ref}
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import io.circe.JsonObject
import munit.CatsEffectSuite
import nebflow.actor.{AgentDef, InteractionHubCommand, InteractionKind, InteractionReply, InteractionRequest}
import nebflow.core.tools.AskHostReplyTool
import nebflow.db.format.PendingRecord
import nebflow.db.{Db, DbConfig, PendingStream, ReadResult}
import nebflow.shared.{PathUtil, UiMessage}

import java.nio.file.Files
import scala.concurrent.duration.*

/**
 * fix3618 —— 死会话的权限请求每次启动重装成「待批准」卡（作者 2026-12-01 07:31 派修）。
 *
 * 缺陷链（现象见 D:/stand-data/pending-asks.json 的 3 条孤儿 Permission）：
 *   1. D-8 启动对账（PendingAskLedger.recoverDbPendingD8）对未闭 permission 单唯一闸门
 *      是 kind != PluginMount——**不查请求方会话死活** ⇒ 请求方会话早已终态／查无此
 *      会话的条目每次启动都被重装成可答卡（答则闭单，不答则永远复活）。
 *   2. 根会话清除面缺失：perm-* 是 hub requestId（非 AskHost correlationId）⇒
 *      AskHostReply 恒报 ASKHOST_REPLY_UNKNOWN_ID；hub CloseRequest 槽位查无时
 *      静默 no-op ⇒ 持久条目删不掉。
 *
 * 修复语义（「死」的判定 = 请求方会话**终态**或**查无此会话**；绝不以「重启过」
 * 或「年龄大」判定——迟到答复/复活会话仍可唤醒的条目原样保留）：
 *   ① 启动对账对死请求方条目不再重装：db 闭单（reason=requester-session-gone）+
 *      关卡帧广播 + root 回执行 + 待办销账 + 一行审计（id/原 root/原因）；
 *   ② 根会话确定性清除面：AskHostReply 对「内存无槽、持久层仍有」的 id 清除并回执
 *      （PENDING_ASK_CLEARED），不再报 unknown；hub CloseRequest 同形态幂等回收。
 */
class PendingAskDeadSessionSpec extends CatsEffectSuite:

  extension (h: nebflow.db.DbHandle)

    private def foldState(stream: PendingStream, requestId: String): IO[Option[PendingRecord]] =
      h.readPending(stream).map {
        case ReadResult.Present(sr) => nebflow.db.Recovery.foldPending(sr.records).find(_.requestId == requestId)
        case _ => None
      }

  /** IO[(临时目录, 句柄)]（PendingDbWiringSpec 同款顺手件）。 */
  private def openDbAt(): IO[(java.nio.file.Path, nebflow.db.DbHandle)] =
    IO.blocking(Files.createTempDirectory("pending-db-fix3618")).flatMap { root =>
      Db.open(DbConfig(dataRoot = root)).map(h => (root, h))
    }

  /** 重装捕获 sink（PendingDbWiringSpec 同款假 ActorRef）。 */
  private def captureSink(): IO[(nebflow.actor.ActorRef[InteractionHubCommand], IO[List[InteractionRequest]])] =
    Ref.of[IO, Vector[InteractionHubCommand]](Vector.empty).map { seen =>
      val sink = new nebflow.actor.ActorRef[InteractionHubCommand]:
        def path = nebflow.actor.ActorPath("test", "sink")
        def !(msg: InteractionHubCommand): IO[Unit] = seen.update(_ :+ msg)
        def ?[R](
          makeMsg: nebflow.actor.ActorRef[R] => InteractionHubCommand,
          timeout: Option[FiniteDuration]
        ): IO[R] =
          IO.raiseError(new UnsupportedOperationException("not used"))
      (sink, seen.get.map(_.toList.collect { case InteractionHubCommand.Request(req) => req }))
    }

  /** bootReconcile 打桩跑一遍（广播/回执/待办销账全捕获）。 */
  private def reconcileWith(
    ledger: PendingAskLedger,
    requesterGone: String => IO[Option[String]]
  ): IO[(PendingAskLedger.Report, List[Json], List[(String, UiMessage)], List[String])] =
    for
      broadcasts <- Ref.of[IO, List[Json]](Nil)
      receipts <- Ref.of[IO, List[(String, UiMessage)]](Nil)
      retired <- Ref.of[IO, List[String]](Nil)
      report <- ledger.bootReconcile(
        broadcast = j => broadcasts.update(_ :+ j),
        appendReceipt = (sid, m) => receipts.update(_ :+ (sid -> m)),
        retireAskTodo = rid => retired.update(_ :+ rid),
        requesterGone = requesterGone
      )
      bc <- broadcasts.get
      rc <- receipts.get
      rt <- retired.get
    yield (report, bc, rc, rt)

  private def permEntry(rid: String, root: String, source: String): PendingAskLedger.Entry =
    PendingAskLedger.Entry(
      requestId = rid,
      kind = "Permission",
      rootSessionId = root,
      sourceSession = source,
      sourceAgent = "nebflow",
      firstQuestion = "-",
      createdAt = 1L
    )

  // ── ① 启动对账：死请求方条目清除而非重装 ──────────────────────────────────

  test("fix3618 ①: dead-requester permission row is cleared at boot, not reinstalled"):
    openDbAt().flatMap { case (_, db) =>
      for
        path <- IO(os.temp.dir() / "pending-asks.json")
        ledger = new PendingAskLedger(path, db = Some(db))
        (sink, reinstalled) <- captureSink()
        _ = ledger.attachReinstallSink(sink)
        _ <- ledger.record(permEntry("perm-dead-1", "delegate-nebflow-d580c995", "node-e667331c"))
        gate = (sid: String) =>
          if sid == "node-e667331c" then IO.pure(Some("flowmap-terminal(status=completed)")) else IO.pure(None)
        (report, bc, rc, rt) <- reconcileWith(ledger, gate)
        msgs <- reinstalled
        _ = assertEquals(msgs, Nil, "死会话条目不得重装成卡（基点红：现行实现重装）")
        row <- db.foldState(PendingStream.Permission, "perm-dead-1")
        _ = assertEquals(row.map(_.state), Some(PendingRecord.StateClosed), "持久条目应清除（db 闭单行）")
        _ = assertEquals(row.flatMap(_.closeReason), Some("requester-session-gone"))
        _ = assertEquals(row.flatMap(_.closedBy), Some("boot-reconcile"))
        _ = assertEquals(report.dbCleared, 1, "报告应带 cleared 计数")
        _ = assertEquals(report.dbReinstalled, 0)
        _ = assert(
          bc.exists(f =>
            f.hcursor.downField("type").as[String].toOption.contains("askUserClosed") &&
              f.hcursor.downField("requestId").as[String].toOption.contains("perm-dead-1") &&
              f.hcursor.downField("reason").as[String].toOption.contains("requester-session-gone")
          ),
          "关卡帧广播在场（reason=requester-session-gone）"
        )
        _ = assert(rc.exists(_._1 == "delegate-nebflow-d580c995"), "原 root 会话历史回执行在场")
        _ = assert(rt.contains("perm-dead-1"), "待办镜像销账在场")
        left <- ledger.load()
        _ = assertEquals(left, Nil, "台账文件清空")
      yield ()
      end for
    }

  // ── ② 误伤护栏：存活请求方条目原样重装 ────────────────────────────────────

  test("fix3618 ②: alive-requester row is still reinstalled (late-answer semantics intact)"):
    openDbAt().flatMap { case (_, db) =>
      for
        path <- IO(os.temp.dir() / "pending-asks.json")
        ledger = new PendingAskLedger(path, db = Some(db))
        (sink, reinstalled) <- captureSink()
        _ = ledger.attachReinstallSink(sink)
        _ <- ledger.record(permEntry("perm-alive-1", "delegate-root-a", "node-alive-1"))
        // 判据外/存活（None）⇒ 与现行行为逐字节一致：重装成卡、db 行不动。
        (report, _, _, _) <- reconcileWith(ledger, _ => IO.pure(None))
        msgs <- reinstalled
        _ = assert(msgs.exists(_.requestId == "perm-alive-1"), "存活请求方条目仍重装（迟到答复/复活语义不破）")
        row <- db.foldState(PendingStream.Permission, "perm-alive-1")
        _ = assertEquals(row.map(_.state), Some(PendingRecord.StateOpen), "db 行保持 open")
        _ = assertEquals(report.dbReinstalled, 1)
        _ = assertEquals(report.dbCleared, 0)
      yield ()
      end for
    }

  // ── ③ 判定面（delegate 分支）：终态行 ⇒ 死；非终态 ⇒ 活；查无 ⇒ 死 ─────────

  private def taskRow(tid: String, status: String): nebflow.shared.SubAgentTask =
    nebflow.shared.SubAgentTask(
      taskId = tid,
      parentSessionId = "parent-1",
      agentName = "nebflow",
      prompt = "p",
      description = "d",
      status = status,
      retryCount = 0,
      spawnedAt = 0L,
      completedAt = None,
      lastError = None,
      source = "delegate"
    )

  test("fix3618 ③: gate — terminal task row ⇒ gone; running/pending-recovery ⇒ alive; unknown id ⇒ gone"):
    val tmp = os.temp.dir()
    val previous = PathUtil.dataRoot
    val port = new nebflow.core.SubAgentTaskStorePort:
      def recordTask(task: nebflow.shared.SubAgentTask): IO[Unit] = IO.unit
      def updateStatus(
        parentSessionId: String,
        taskId: String,
        status: String,
        retryCount: Option[Int],
        lastError: Option[String],
        completedAt: Option[Long]
      ): IO[Unit] = IO.unit
      def findRunningTasks: IO[List[nebflow.shared.SubAgentTask]] = IO.pure(Nil)
      def findByTaskId(taskId: String): IO[Option[nebflow.shared.SubAgentTask]] = taskId match
        case "delegate-fin-1" => IO.pure(Some(taskRow(taskId, "cancelled")))
        case "delegate-run-1" => IO.pure(Some(taskRow(taskId, "running")))
        case "delegate-rec-1" => IO.pure(Some(taskRow(taskId, "pending-recovery")))
        case _ => IO.pure(None)
    (for
      _ <- IO(PathUtil.setDataRoot(tmp))
      gate = PendingAskSessionGate.requesterGone(port, (_: String) => IO.pure(None))
      goneFin <- gate("delegate-fin-1")
      _ = assert(goneFin.isDefined, "终态任务行（cancelled）⇒ 请求方已死")
      aliveRun <- gate("delegate-run-1")
      _ = assertEquals(aliveRun, None, "running ⇒ 存活（不得误清）")
      aliveRec <- gate("delegate-rec-1")
      _ = assertEquals(aliveRec, None, "pending-recovery（可复活）⇒ 存活（不得误清）")
      goneUnknown <- gate("delegate-vanished-42")
      _ = assert(goneUnknown.exists(_.contains("not-found")), "查无此会话 ⇒ 死")
      aliveOther <- gate("sess-some-root-session")
      _ = assertEquals(aliveOther, None, "判据外 id 形态 ⇒ 保守存活（不误清）")
    yield ()).guarantee(IO { PathUtil.setDataRoot(previous); os.remove.all(tmp) })

  // ── ④ FlowMapNodeProbe：项目 / 作用域 / 归档三族落盘事实 ──────────────────

  test("fix3618 ④: probe reads project/scoped/archive families; gate node branch judges terminal"):
    val tmp = os.temp.dir()
    def ws(name: String) = tmp / name
    val wsA = ws("wsA"); val wsB = ws("wsB"); val wsC = ws("wsC")
    val roots = List(wsA, wsB, wsC).map(_ / ".nebflow")
    val write = (f: os.Path, content: String) => IO.blocking { os.makeDir.all(f / os.up); os.write.over(f, content) }
    for
      _ <- write(
        wsA / ".nebflow" / "flow-map.json",
        """{"project":"a","nodes":{"n1":{"sessionRef":"node-abc","status":"completed"}}}"""
      )
      _ <- write(
        wsB / ".nebflow" / "flow-maps" / "scope-1" / "flow-map.json",
        """{"project":"b","nodes":{"n2":{"sessionRef":"node-def","status":"running"}}}"""
      )
      _ <- write(
        wsC / ".nebflow" / "flow-map-archive" / "b1.json",
        """{"batch":"b1","nodes":{"n3":{"sessionRefVerify":"node-ghi","status":"failed"}}}"""
      )
      abc <- nebflow.core.project.FlowMapNodeProbe.statusOfSession("node-abc", roots)
      _ = assertEquals(abc, Some("completed"), "项目活动区命中")
      defg <- nebflow.core.project.FlowMapNodeProbe.statusOfSession("node-def", roots)
      _ = assertEquals(defg, Some("running"), "作用域图命中")
      ghi <- nebflow.core.project.FlowMapNodeProbe.statusOfSession("node-ghi", roots)
      _ = assertEquals(ghi, Some("failed"), "归档批文件命中（sessionRefVerify 同判据）")
      zzz <- nebflow.core.project.FlowMapNodeProbe.statusOfSession("node-zzz", roots)
      _ = assertEquals(zzz, None, "查无此节点")
      gate = PendingAskSessionGate.requesterGone(
        new nebflow.core.SubAgentTaskStorePort:
          def recordTask(task: nebflow.shared.SubAgentTask): IO[Unit] = IO.unit
          def updateStatus(
            parentSessionId: String,
            taskId: String,
            status: String,
            retryCount: Option[Int],
            lastError: Option[String],
            completedAt: Option[Long]
          ): IO[Unit] = IO.unit
          def findRunningTasks: IO[List[nebflow.shared.SubAgentTask]] = IO.pure(Nil)
          def findByTaskId(taskId: String): IO[Option[nebflow.shared.SubAgentTask]] = IO.pure(None)
        ,
        (sid: String) => nebflow.core.project.FlowMapNodeProbe.statusOfSession(sid, roots)
      )
      dead <- gate("node-abc")
      _ = assert(dead.exists(_.contains("terminal")), "终态节点 ⇒ 死")
      alive <- gate("node-def")
      _ = assertEquals(alive, None, "非终态节点（running）⇒ 存活（不误清）")
      vanished <- gate("node-zzz")
      _ = assert(vanished.exists(_.contains("not-found")), "查无此会话 ⇒ 死")
    yield ()

  // ── ⑤ 根会话确定性清除面：AskHostReply ────────────────────────────────────

  /** null-容忍 SharedResources（AskAnswerLandingSpec 同款构造形态）+ 清除面注入。 */
  private def testResources(
    clearFn: Option[String => IO[Option[String]]]
  ): nebflow.agent.SharedResources =
    new nebflow.agent.SharedResources(
      llm = null,
      dispatcher = null,
      sessionStore = null,
      projectRoot = os.pwd,
      thinkingConfigRef = Ref.unsafe[IO, nebflow.shared.ThinkingConfig](nebflow.shared.ThinkingConfig()),
      rateLimiter = null,
      fileChangeTracker = null,
      contextWindow = 100_000,
      agentLibrary = null,
      taskStore = null,
      historyArchiver = null,
      fileLockManager = null,
      sessionModelOverrides = Ref.unsafe[IO, Map[String, nebflow.llm.ModelCandidate]](Map.empty),
      providerRegistry = null,
      healthMonitor = null,
      actorSystem = null,
      voiceMutedRef = Ref.unsafe[IO, Boolean](false),
      pendingAskClearRef = Ref.unsafe[IO, Option[String => IO[Option[String]]]](clearFn)
    )

  private def rootCtx(resources: nebflow.agent.SharedResources): nebflow.core.tools.ToolContext =
    nebflow.core.tools.ToolContext(
      projectRoot = "",
      sessionId = Some("root-main"),
      agentDef = Some(AgentDef(name = "Nebula", description = "root")),
      sharedResources = Some(resources)
    )

  test("fix3618 ⑤: AskHostReply clears a persisted-only pending-ask id and receipts"):
    val tmp = os.temp.dir()
    val previous = PathUtil.dataRoot
    (for
      _ <- IO(PathUtil.setDataRoot(tmp))
      (root, db) <- openDbAt()
      ledger = new PendingAskLedger(tmp / "pending-asks.json", db = Some(db))
      _ <- ledger.record(permEntry("perm-ec4eeb52008b4a9c", "delegate-nebflow-d580c995", "node-e667331c"))
      // 生产装配同款 fn（GatewayMain pendingAskClear 面：查台账 → withdraw → 回执）。
      fn = (rid: String) =>
        ledger.findOpen(rid).flatMap {
          case None => IO.pure(None)
          case Some(e) =>
            ledger
              .withdraw(rid, "root", "root-withdrew")
              .as(Some(s"kind=${e.kind} rootSessionId=${e.rootSessionId} source=${e.sourceAgent}/${e.sourceSession}"))
        }
      resources = testResources(Some(fn))
      result <- AskHostReplyTool.call(
        JsonObject("correlationId" -> "perm-ec4eeb52008b4a9c".asJson, "decision" -> "withdraw".asJson),
        rootCtx(resources)
      )
      _ = assert(result.isRight, "持久层有的 id 不得再报 unknown")
      _ = assert(result.exists(_.contains("PENDING_ASK_CLEARED")), "回执说明已清除")
      left <- ledger.load()
      _ = assertEquals(left, Nil, "台账条目已删除")
      row <- db.foldState(PendingStream.Permission, "perm-ec4eeb52008b4a9c")
      _ = assertEquals(row.map(_.state), Some(PendingRecord.StateClosed), "db 行已闭单")
      _ = assertEquals(row.flatMap(_.closeReason), Some("root-withdrew"))
      _ = assertEquals(row.flatMap(_.closedBy), Some("root"))
    yield ()).guarantee(IO { PathUtil.setDataRoot(previous); os.remove.all(tmp) })

  test("fix3618 ⑤b: unwired face or truly-unknown id still yields ASKHOST_REPLY_UNKNOWN_ID"):
    val tmp = os.temp.dir()
    val previous = PathUtil.dataRoot
    (for
      _ <- IO(PathUtil.setDataRoot(tmp))
      ledger = new PendingAskLedger(os.temp.dir() / "pending-asks.json", db = None)
      fn = (rid: String) => ledger.findOpen(rid).map(_.map(e => s"kind=${e.kind}")) // 空台账 ⇒ 恒 None
      unwired <- AskHostReplyTool.call(
        JsonObject("correlationId" -> "perm-nowhere-1".asJson, "decision" -> "x".asJson),
        rootCtx(testResources(None))
      )
      _ = assert(unwired.left.exists(_.message.contains("ASKHOST_REPLY_UNKNOWN_ID")), "未接线 ⇒ 原 unknown 语义保留")
      wiredNoEntry <- AskHostReplyTool.call(
        JsonObject("correlationId" -> "perm-nowhere-2".asJson, "decision" -> "x".asJson),
        rootCtx(testResources(Some(fn)))
      )
      _ = assert(wiredNoEntry.left.exists(_.message.contains("ASKHOST_REPLY_UNKNOWN_ID")), "接线但查无条目 ⇒ unknown 语义保留")
    yield ()).guarantee(IO { PathUtil.setDataRoot(previous); os.remove.all(tmp) })

  // ── ⑥ hub CloseRequest：槽位查无时回收持久孤儿 ────────────────────────────

  test("fix3618 ⑥: hub CloseRequest reclaims a persisted-only orphan (slot absent), idempotent"):
    openDbAt().flatMap { case (_, db) =>
      for
        path <- IO(os.temp.dir() / "pending-asks.json")
        ledger = new PendingAskLedger(path, db = Some(db))
        _ <- ledger.record(permEntry("perm-orphan-hub", "delegate-root-9", "node-dead9"))
        system = nebflow.actor.ActorSystem("fix3618-hub")
        hub <- system.spawn(InteractionHub(ledger = Some(ledger)), "hub-fix3618")
        frames <- Ref.of[IO, List[Json]](Nil)
        _ <- hub ! InteractionHubCommand.RegisterRoot("root-x", j => frames.update(_ :+ j))
        _ <- hub ! InteractionHubCommand.CloseRequest("perm-orphan-hub")
        _ <- IO.sleep(200.millis) // hub forkTurn 异步收口
        left <- ledger.load()
        _ = assertEquals(left, Nil, "持久条目已删除")
        row <- db.foldState(PendingStream.Permission, "perm-orphan-hub")
        _ = assertEquals(row.map(_.state), Some(PendingRecord.StateClosed), "db 行已闭单")
        _ = assertEquals(row.flatMap(_.closeReason), Some("caller-withdrew"))
        _ = assertEquals(row.flatMap(_.closedBy), Some("hub"))
        fs <- frames.get
        _ = assert(
          fs.exists(f =>
            f.hcursor.downField("type").as[String].toOption.contains("askUserClosed") &&
              f.hcursor.downField("requestId").as[String].toOption.contains("perm-orphan-hub") &&
              f.hcursor.downField("reason").as[String].toOption.contains("caller-withdrew") &&
              f.hcursor.downField("sourceSession").as[String].toOption.contains("node-dead9")
          ),
          "关卡帧广播在场（条目自带的 sourceSession）"
        )
        _ <- hub ! InteractionHubCommand.CloseRequest("perm-orphan-hub") // 幂等重放
        _ <- IO.sleep(100.millis)
        fs2 <- frames.get
        _ = assertEquals(fs2.length, fs.length, "二次撤回零新增帧（幂等 no-op）")
        _ <- system.stopAll
      yield ()
      end for
    }

  // ── ⑦ 台账清除面单元：findOpen / withdraw 幂等 ───────────────────────────

  test("fix3618 ⑦: ledger findOpen/withdraw — returns pre-clear entry, idempotent second call"):
    openDbAt().flatMap { case (_, db) =>
      for
        path <- IO(os.temp.dir() / "pending-asks.json")
        ledger = new PendingAskLedger(path, db = Some(db))
        _ <- ledger.record(permEntry("perm-w-1", "delegate-root-w", "node-w"))
        before <- ledger.findOpen("perm-w-1")
        _ = assert(before.isDefined, "未闭条目可查")
        cleared <- ledger.withdraw("perm-w-1", "root", "root-withdrew")
        _ = assertEquals(cleared.map(_.requestId), Some("perm-w-1"), "返回清除前条目")
        again <- ledger.withdraw("perm-w-1", "root", "root-withdrew")
        _ = assertEquals(again, None, "二次清除 = None（幂等）")
        open <- ledger.findOpen("perm-w-1")
        _ = assertEquals(open, None)
        row <- db.foldState(PendingStream.Permission, "perm-w-1")
        _ = assertEquals(row.flatMap(_.closeReason), Some("root-withdrew"), "db 闭单带语义原因")
      yield ()
      end for
    }

end PendingAskDeadSessionSpec
