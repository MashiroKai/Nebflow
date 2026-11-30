package nebflow.gateway.ws

import cats.effect.unsafe.implicits.global
import cats.effect.{IO, Ref}
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.actor.ActorSystem
import nebflow.agent.{SharedResources, SpecResources, StubLlm}
import nebflow.core.scheduler.{DoneRecord, ScheduledTask, ScheduledTaskStore}
import nebflow.gateway.*
import nebflow.service.ConfigService
import nebflow.shared.{NebflowLogger, PathUtil}

/**
 * 待办体系统一批（2026-11-04）·**帧级契约钉**：`WsTasksWorkspaceHandlers` 的四条
 * 待办读写腿（create / completeTodo / uncompleteTodo / delete / update / list）。
 *
 * 为什么在帧层钉而不是只钉 store：下游两个前端节点（胶囊 / 面板）照这份报告施工，
 * 它们消费的是**帧型与行字段**——store 语义绿不等于帧契约对。本 spec 走
 * `WsDispatch.handlers(<msgType>)` 真入口（真 handler + 真 store + 真 DoneRecord
 * JSONL，只有 ctx 的无关依赖按既有 `ChatCtx`/`BrowseCtx` 纪律置 null）。
 *
 * 覆盖：① create 收 priority 并钳位落库；② list scope:all 的字段/排序/已完成过滤
 * 与 includeCompleted opt-in；③ completeTodo = 软删（行留库 + completedAt 置位 +
 * DoneRecord 一条 via:"ws"）+ 新帧 scheduledTaskCompleted 与老帧 scheduledTaskDeleted
 * **双发**（老前端零改动）；④ completeTodo 幂等（重复打卡不虚涨周报）；⑤
 * uncompleteTodo 清完成态 + via:"undo" 反向事件 + 幂等；⑥ deleteScheduledTask 仍物理
 * 删；⑦ updateScheduledTask 收 priority（定时任务面无副作用）；⑧ 已完成 todo 不被
 * 浮出（跨层收口）。
 */
class TodoUnifyFramesSpec extends CatsEffectSuite:

  private val tempRoot: os.Path = os.pwd / "target" / "test-todo-unify-frames"
  private val store = new ScheduledTaskStore(tempRoot / "scheduled-tasks")
  private val originalRoot = PathUtil.dataRoot

  override def beforeEach(context: BeforeEach): Unit =
    if os.exists(tempRoot) then os.remove.all(tempRoot)
    os.makeDir.all(tempRoot / "scheduled-tasks")
    PathUtil.setDataRoot(tempRoot)

  override def afterAll(): Unit =
    PathUtil.setDataRoot(originalRoot)
    if os.exists(tempRoot) then os.remove.all(tempRoot)

  private val now = System.currentTimeMillis()
  private val past = now - 60_000L

  private def todo(
    id: String,
    triggerAt: Long = past,
    priority: Int = 0,
    completedAt: Option[Long] = None,
    sessionId: String = "s1"
  ): ScheduledTask =
    ScheduledTask(
      id = id,
      sessionId = sessionId,
      content = s"待办 $id",
      triggerAt = triggerAt,
      createdAt = 1_000L,
      kind = Some(ScheduledTask.KindTodo),
      priority = priority,
      completedAt = completedAt
    )

  /**
   * 只喂待办读写腿的 ctx（`WsBrowseDeviceLegSpec.browseCtx` / `ChainViewWsEntrySpec.chatCtx`
   *  同款 null 占位纪律：腿读不到的依赖刻意置 null，越界即 NPE 报警，不静默蒙混）。
   */
  private def ctx(res: SharedResources): WsDispatchCtx =
    WsDispatchCtx(
      logger = NebflowLogger.forName("todo.unify.frames.spec"),
      sessionService = null,
      agentService = null,
      configService = ConfigService,
      configRef = null,
      sessionStore = null,
      sharedResources = res,
      mcpManager = null,
      sttServiceRef = null,
      textSearch = null,
      sessionTextBuffers = null,
      sessionThinkingBuffers = null,
      sessionTurnStarts = null,
      replayPendingAsksImpl = null,
      listAllPendingAsksImpl = null,
      applyPermissionUpgradeImpl = null,
      persistGlobalSafetyModeImpl = null,
      removeRootAgentImpl = null,
      stopChildDelegateActorsImpl = null,
      forwardInteractionAnswerImpl = null,
      isRootScopeSessionImpl = null,
      compactThresholdInfoImpl = null,
      ensureAgentImpl = null,
      maybeSessionKickImpl = null,
      broadcastServerConfigImpl = null,
      persistThinkingConfigImpl = null,
      persistWorkScheduleImpl = null,
      persistMcpServerEnabledImpl = null,
      broadcastMcpServersUpdateImpl = null,
      sendAgentSessionListImpl = null,
      sendAgentSessionListByNameImpl = null,
      sendMemoryStatusImpl = null,
      sendToolsListImpl = null,
      expandTildeImpl = null,
      wsBrowseEventImpl = null,
      browseResultFrameImpl = null,
      browseErrorFrameImpl = null,
      browseEntryCapImpl = 0,
      resolveExplorerBaseRootImpl = null,
      admitWorkOrRefuseImpl = null,
      handleUserTextImpl = null,
      deviceProvenanceImpl = null,
      skipCurrentFreezeWindowImpl = null,
      executeAskImpl = null,
      executeSkillImpl = null,
      resolveRootSessionIdImpl = null,
      projectCreateBroadcastImpl = null
    )

  /**
   * 起一套隔离资源（dataRoot 已在 beforeEach 指到 temp ⇒ scheduledTaskStore /
   *  doneRecordStore 都落在 temp 下，零写真实 ~/.stand）。
   */
  private def withRig[A](f: (WsDispatchCtx, SharedResources) => IO[A]): IO[A] =
    for
      system <- IO(ActorSystem(s"todo-unify-${scala.util.Random.nextInt(1000000)}"))
      res0 <- SpecResources.mkResources(system, tempRoot, new StubLlm().handle)
      res = res0.copy(scheduledTaskStore = store)
      a <- f(ctx(res), res)
      _ <- system.stopAll.handleErrorWith(_ => IO.unit)
    yield a

  /** 发一帧，收集该处理器回给这条连接的全部帧。 */
  private def send(ctx: WsDispatchCtx, msgType: String, frame: String): IO[List[Json]] =
    for
      frames <- Ref.of[IO, List[Json]](Nil)
      watch = new ExplorerWatchSession(_ => IO.unit, ctx.logger, live = false)
      _ <- WsDispatch.handlers(msgType)(ctx, frame, (j: Json) => frames.update(_ :+ j), watch)
      out <- frames.get
    yield out

  private def types(frames: List[Json]): List[String] =
    frames.flatMap(_.hcursor.get[String]("type").toOption)

  private def rowOf(frames: List[Json], idx: Int = 0): Json =
    frames.lift(idx).flatMap(_.hcursor.downField("task").focus).getOrElse(Json.Null)

  test("human event task priority persists, edits and clears") {
    withRig { (c, res) =>
      val frame =
        s"""{"type":"createScheduledTask","sessionId":"s1","eventTask":true,"content":"task","triggerAt":${now + 3600000L},"priority":2}"""
      for
        _ <- send(c, "createScheduledTask", frame)
        created <- res.scheduledTaskStore.loadTasks("s1")
        id = created.head.id
        _ <- send(
          c,
          "updateScheduledTask",
          s"""{"type":"updateScheduledTask","eventTask":true,"id":"$id","priority":3}"""
        )
        updated <- res.scheduledTaskStore.loadTasks("s1")
        _ <- send(
          c,
          "updateScheduledTask",
          s"""{"type":"updateScheduledTask","eventTask":true,"id":"$id","priority":null}"""
        )
        cleared <- res.scheduledTaskStore.loadTasks("s1")
      yield
        assertEquals(created.head.priority, 2)
        assertEquals(updated.head.priority, 3)
        assertEquals(cleared.head.priority, 0)
    }
  }

  test("event task creation rejects priority outside the accepted range") {
    withRig { (c, res) =>
      val frame =
        s"""{"type":"createScheduledTask","sessionId":"s1","eventTask":true,"content":"task","triggerAt":${now + 3600000L},"priority":4}"""
      for
        result <- send(c, "createScheduledTask", frame)
        rows <- res.scheduledTaskStore.loadTasks("s1")
      yield
        assertEquals(types(result), List("error"))
        assertEquals(rows, Nil)
    }
  }

  test("event task creation rejects an explicitly blank condition") {
    withRig { (c, res) =>
      val frame =
        s"""{"type":"createScheduledTask","sessionId":"s1","eventTask":true,"content":"task","triggerAt":${now + 3600000L},"condition":"   "}"""
      for
        result <- send(c, "createScheduledTask", frame)
        rows <- res.scheduledTaskStore.loadTasks("s1")
      yield
        assertEquals(types(result), List("error"))
        assertEquals(rows, Nil)
    }
  }

  test("event task preview parses explicit time without writing a task") {
    withRig { (c, res) =>
      val frame = Json
        .obj(
          "type" -> "previewEventTask".asJson,
          "originalInput" -> "in 2 hours".asJson,
          "timeZone" -> "Asia/Shanghai".asJson
        )
        .noSpaces
      for
        result <- send(c, "previewEventTask", frame)
        rows <- res.scheduledTaskStore.getAllPendingTasks
      yield
        assertEquals(types(result), List("eventTaskPreview"))
        assertEquals(result.head.hcursor.get[String]("originalInput").toOption, Some("in 2 hours"))
        assert(result.head.hcursor.get[Long]("triggerAt").toOption.exists(_ > System.currentTimeMillis()))
        assertEquals(rows, Nil)
    }
  }

  test("event task parse fallback preserves original input without guessing a schedule") {
    withRig { (c, res) =>
      val text = "remind me whenever it feels right"
      val frame = Json
        .obj("type" -> "previewEventTask".asJson, "sessionId" -> "s1".asJson, "originalInput" -> text.asJson)
        .noSpaces
      for
        _ <- IO(assert(WsDispatch.handlers.contains("previewEventTask"), "preview handler must exist"))
        result <- send(c, "previewEventTask", frame)
        rows <- res.scheduledTaskStore.loadTasks("s1")
      yield
        assertEquals(types(result), List("eventTaskFormFallback"))
        assertEquals(result.head.hcursor.get[String]("originalInput").toOption, Some(text))
        assertEquals(result.head.hcursor.downField("triggerAt").focus, None)
        assertEquals(result.head.hcursor.downField("condition").focus, None)
        assertEquals(rows, Nil)
    }
  }

  test("legacy update rejects invalid repeat and leaves the stored row unchanged") {
    withRig { (c, res) =>
      val task = ScheduledTask("repeat-legacy", "s1", "before", now + 3600000L, now, repeat = Some("daily"))
      for
        _ <- res.scheduledTaskStore.addTask(task)
        result <- send(
          c,
          "updateScheduledTask",
          """{"type":"updateScheduledTask","id":"repeat-legacy","repeat":"bad-repeat"}"""
        )
        saved <- res.scheduledTaskStore.loadTasks("s1")
      yield
        assertEquals(types(result), List("error"))
        assertEquals(saved.head.repeat, Some("daily"))
    }
  }

  test("concurrent event task patches preserve both fields") {
    import cats.effect.Deferred
    import cats.effect.testkit.TestControl
    withRig { (c, res) =>
      val task = ScheduledTask("patch-race", "s1", "content", now + 3600000L, now, source = Some("user"))
      for
        _ <- res.scheduledTaskStore.addTask(task)
        bothRead <- Deferred[IO, Unit]
        count <- Ref.of[IO, Int](0)
        racing = new ScheduledTaskStore(tempRoot / "scheduled-tasks"):
          override def findTaskById(id: String): IO[Option[ScheduledTask]] =
            super.findTaskById(id).flatTap { _ =>
              count.updateAndGet(_ + 1).flatMap(n => if n == 2 then bothRead.complete(()).void else bothRead.get)
            }
        raceCtx = ctx(res.copy(scheduledTaskStore = racing))
        _ <- TestControl.executeEmbed(
          (
            send(
              raceCtx,
              "updateScheduledTask",
              """{"type":"updateScheduledTask","id":"patch-race","eventTask":true,"name":"new"}"""
            ),
            send(
              raceCtx,
              "updateScheduledTask",
              """{"type":"updateScheduledTask","id":"patch-race","eventTask":true,"condition":"git-tip:/repo"}"""
            )
          ).parTupled
        )
        saved <- res.scheduledTaskStore.loadTasks("s1")
      yield
        assertEquals(saved.head.name, Some("new"))
        assertEquals(saved.head.condition, Some("git-tip:/repo"))
    }
  }

  test("event task edit response exposes its saved condition") {
    withRig { (c, res) =>
      val task = ScheduledTask("edit-condition", "s1", "before", now + 3600000L, now, source = Some("user"))
      for
        _ <- res.scheduledTaskStore.addTask(task)
        frames <- send(
          c,
          "updateScheduledTask",
          """{"type":"updateScheduledTask","id":"edit-condition","eventTask":true,"condition":"git-tip:/repo"}"""
        )
      yield
        assertEquals(types(frames), List("scheduledTaskUpdated"))
        assertEquals(rowOf(frames).hcursor.get[String]("condition").toOption, Some("git-tip:/repo"))
    }
  }

  test("human event task rejects invalid repeat rather than persisting it") {
    withRig { (c, res) =>
      val frame =
        s"""{"type":"createScheduledTask","sessionId":"s1","eventTask":true,"content":"task","triggerAt":${now + 3600000L},"repeat":"bad-repeat"}"""
      for
        result <- send(c, "createScheduledTask", frame)
        saved <- res.scheduledTaskStore.loadTasks("s1")
      yield
        assertEquals(types(result), List("error"))
        assertEquals(saved, Nil)
    }
  }

  test("event task pause and resume are idempotent, cancel can be retried") {
    withRig { (c, res) =>
      val task = ScheduledTask("control-event", "s1", "content", now + 3600000L, now, source = Some("user"))
      def frame(action: String) = s"""{"type":"setEventTaskState","id":"control-event","action":"$action"}"""
      for
        _ <- IO(
          assert(WsDispatch.handlers.contains("setEventTaskState"), "event task control handler must be registered")
        )
        _ <- res.scheduledTaskStore.addTask(task)
        pause <- send(c, "setEventTaskState", frame("pause"))
        pauseAgain <- send(c, "setEventTaskState", frame("pause"))
        paused <- res.scheduledTaskStore.findTaskById(task.id)
        resume <- send(c, "setEventTaskState", frame("resume"))
        resumeAgain <- send(c, "setEventTaskState", frame("resume"))
        resumed <- res.scheduledTaskStore.findTaskById(task.id)
        cancel <- send(c, "setEventTaskState", frame("cancel"))
        cancelAgain <- send(c, "setEventTaskState", frame("cancel"))
        removed <- res.scheduledTaskStore.findTaskById(task.id)
      yield
        assertEquals(types(pause), List("eventTaskState"))
        assertEquals(types(pauseAgain), List("eventTaskState"))
        assertEquals(paused.map(_.enabled), Some(false))
        assertEquals(types(resume), List("eventTaskState"))
        assertEquals(types(resumeAgain), List("eventTaskState"))
        assertEquals(resumed.map(_.enabled), Some(true))
        assertEquals(types(cancel), List("eventTaskState"))
        assertEquals(types(cancelAgain), List("eventTaskState"))
        assertEquals(removed, None)
    }
  }

  test("human event task edit updates name and condition and preserves origin") {
    withRig { (c, res) =>
      val task = ScheduledTask(
        "edit-event",
        "s1",
        "before",
        now + 3600000L,
        now,
        source = Some("user"),
        name = Some("old"),
        condition = Some("old condition")
      )
      for
        _ <- res.scheduledTaskStore.addTask(task)
        frames <- send(
          c,
          "updateScheduledTask",
          """{"type":"updateScheduledTask","id":"edit-event","eventTask":true,"name":"new","condition":"git-tip:/repo"}"""
        )
        saved <- res.scheduledTaskStore.loadTasks("s1")
      yield
        assertEquals(types(frames), List("scheduledTaskUpdated"))
        assertEquals(saved.head.name, Some("new"))
        assertEquals(saved.head.condition, Some("git-tip:/repo"))
        assertEquals(saved.head.source, Some("user"))
    }
  }

  test("human notification task creation preserves policy and rejects unknown policies") {
    withRig { (c, res) =>
      val trigger = now + 3600000L
      val base =
        s""""sessionId":"s1","eventTask":true,"content":"remind me","originalInput":"remind me later","triggerAt":$trigger"""
      for
        good <- send(
          c,
          "createScheduledTask",
          s"""{"type":"createScheduledTask",$base,"executionPolicy":"notification"}"""
        )
        bad <- send(
          c,
          "createScheduledTask",
          s"""{"type":"createScheduledTask",$base,"executionPolicy":"unexpected"}"""
        )
        saved <- res.scheduledTaskStore.loadTasks("s1")
      yield
        assertEquals(types(good), List("scheduledTaskCreated"))
        assertEquals(types(bad), List("error"))
        assertEquals(saved.size, 1)
        assertEquals(saved.head.executionPolicy, Some("notification"))
    }
  }

  test("human event task creation persists original input and validated schedule") {
    withRig { (c, res) =>
      val trigger = now + 3600000L
      val frame =
        s"""{"type":"createScheduledTask","sessionId":"s1","eventTask":true,"content":"review","originalInput":"review tomorrow","triggerAt":$trigger,"repeat":"daily","condition":"git-tip:/repo"}"""
      for
        frames <- send(c, "createScheduledTask", frame)
        saved <- res.scheduledTaskStore.loadTasks("s1")
      yield
        assertEquals(types(frames), List("scheduledTaskCreated"))
        assertEquals(saved.head.source, Some("user"))
        assertEquals(saved.head.condition, Some("git-tip:/repo"))
        assertEquals(saved.head.asJson.hcursor.get[String]("originalInput").toOption, Some("review tomorrow"))
    }
  }

  test("event task scope includes cross-session paused and conditional tasks without changing legacy lists") {
    withRig { (c, res) =>
      val once = ScheduledTask("event-once", "s1", "once", past, 1000L, source = Some("tool"))
      val recurring = ScheduledTask(
        "event-repeat",
        "s2",
        "repeat",
        past,
        1001L,
        repeat = Some("daily"),
        enabled = false,
        condition = Some("git-tip:/repo"),
        source = Some("user")
      )
      val legacy = ScheduledTask("event-legacy", "s2", "old", past, 1002L)
      val reminder = todo("legacy-todo")
      for
        _ <- List(once, recurring, legacy, reminder).traverse_(res.scheduledTaskStore.addTask)
        before <- send(c, "listScheduledTasks", """{"type":"listScheduledTasks","scope":"all"}""")
        sessionBefore <- send(c, "listScheduledTasks", """{"type":"listScheduledTasks","sessionId":"s1"}""")
        result <- send(c, "listScheduledTasks", """{"type":"listScheduledTasks","scope":"event-tasks"}""")
        after <- send(c, "listScheduledTasks", """{"type":"listScheduledTasks","scope":"all"}""")
        sessionAfter <- send(c, "listScheduledTasks", """{"type":"listScheduledTasks","sessionId":"s1"}""")
      yield
        assertEquals(before, after)
        assertEquals(sessionBefore, sessionAfter)
        assertEquals(result.size, 1, "event task query must return one response")
        val rows = result.head.hcursor.downField("tasks").as[List[Json]].toOption.getOrElse(Nil)
        assertEquals(
          rows.flatMap(_.hcursor.get[String]("id").toOption).toSet,
          Set("event-once", "event-repeat", "event-legacy")
        )
        val repeat = rows.find(_.hcursor.get[String]("id").toOption.contains("event-repeat")).get
        assertEquals(repeat.hcursor.get[Boolean]("enabled").toOption, Some(false))
        assertEquals(repeat.hcursor.get[String]("condition").toOption, Some("git-tip:/repo"))
        assertEquals(repeat.hcursor.get[String]("source").toOption, Some("user"))
        assertEquals(
          rows
            .find(_.hcursor.get[String]("id").toOption.contains("event-once"))
            .get
            .hcursor
            .get[String]("source")
            .toOption,
          Some("agent")
        )
        assertEquals(
          rows
            .find(_.hcursor.get[String]("id").toOption.contains("event-legacy"))
            .get
            .hcursor
            .get[String]("source")
            .toOption,
          Some("unknown")
        )
    }
  }

  // ==================================================================
  // ① createScheduledTask 收 priority（钳位落库）
  // ==================================================================

  test("creation-zone correction rejects an invalid region without changing the rule") {
    withRig { (c, res) =>
      val at = java.time.Instant.parse("2035-01-01T09:00:00Z").toEpochMilli
      val task = todo("invalid-zone").copy(
        due = Some(nebflow.core.scheduler.TodoDue.Once(at, "Europe/London", "2035-01-01T09:00", None)),
        nextDueAt = Some(at)
      )
      for
        _ <- res.scheduledTaskStore.addTask(task)
        frames <- send(
          c,
          "updateScheduledTask",
          """{"type":"updateScheduledTask","id":"invalid-zone","creationZone":"+09:00"}"""
        )
        saved <- res.scheduledTaskStore.loadTasks("s1")
      yield
        assert(types(frames).contains("error"))
        assertEquals(saved.head.due, task.due)
    }
  }

  test("creation-zone correction refuses todo entries without a due rule") {
    withRig { (c, res) =>
      val task = todo("no-zone-rule")
      for
        _ <- res.scheduledTaskStore.addTask(task)
        frames <- send(
          c,
          "updateScheduledTask",
          """{"type":"updateScheduledTask","id":"no-zone-rule","creationZone":"Asia/Tokyo"}"""
        )
        saved <- res.scheduledTaskStore.loadTasks("s1")
      yield
        assert(types(frames).contains("error"))
        assertEquals(saved.head.due, None)
    }
  }

  test("creation-zone correction rejects a mixed content edit without partial persistence") {
    withRig { (c, res) =>
      val at = java.time.Instant.parse("2035-01-01T09:00:00Z").toEpochMilli
      val task = todo("mixed-zone").copy(
        due = Some(nebflow.core.scheduler.TodoDue.Once(at, "Europe/London", "2035-01-01T09:00", None)),
        nextDueAt = Some(at)
      )
      for
        _ <- res.scheduledTaskStore.addTask(task)
        frames <- send(
          c,
          "updateScheduledTask",
          """{"type":"updateScheduledTask","id":"mixed-zone","creationZone":"Asia/Tokyo","content":"changed"}"""
        )
        saved <- res.scheduledTaskStore.loadTasks("s1")
      yield
        assert(types(frames).contains("error"))
        assertEquals(saved.head.due, task.due)
        assertEquals(saved.head.content, task.content)
    }
  }

  test("explicit creation-zone correction reschedules the stored todo and returns its new rule") {
    withRig { (c, res) =>
      val at = java.time.Instant.parse("2035-01-01T09:00:00Z").toEpochMilli
      val moved = java.time.Instant.parse("2035-01-01T00:00:00Z").toEpochMilli
      val occurrence = nebflow.core.scheduler.TodoOccurrence.create("zone-edit", at, 0L)
      val task = todo("zone-edit").copy(
        due = Some(nebflow.core.scheduler.TodoDue.Once(at, "Europe/London", "2035-01-01T09:00", None)),
        nextDueAt = Some(at),
        occurrences = List(occurrence)
      )
      for
        _ <- res.scheduledTaskStore.addTask(task)
        frames <- send(
          c,
          "updateScheduledTask",
          """{"type":"updateScheduledTask","id":"zone-edit","sessionId":"s1","creationZone":"Asia/Tokyo"}"""
        )
        saved <- res.scheduledTaskStore.loadTasks("s1")
      yield
        assert(types(frames).contains("scheduledTaskUpdated"), s"frames: $frames")
        assertEquals(saved.head.occurrences.head.scheduledAt, moved)
        assertEquals(rowOf(frames).hcursor.downField("due").get[String]("zoneId").toOption, Some("Asia/Tokyo"))
    }
  }

  test("retry of an already persisted past deadline returns the durable row") {
    withRig { (c, res) =>
      val id = "a2b4c6d8-1234-4abc-8def-123456789abc"
      val at = now - 60000L
      val wall = java.time.Instant.ofEpochMilli(at).atZone(java.time.ZoneId.of("Asia/Tokyo")).toLocalDateTime.toString
      val row = todo(id, sessionId = "s1").copy(
        content = "remind me",
        source = Some("user"),
        due = Some(nebflow.core.scheduler.TodoDue.Once(at, "Asia/Tokyo", wall, None)),
        nextDueAt = Some(at)
      )
      val frame =
        s"""{"type":"createScheduledTask","sessionId":"s1","requestId":"$id","kind":"todo","content":"remind me","triggerAt":$at,"device":{"timeZone":"Asia/Tokyo"}}"""
      for
        _ <- res.scheduledTaskStore.addTask(row)
        frames <- send(c, "createScheduledTask", frame)
        saved <- res.scheduledTaskStore.loadTasks("s1")
      yield
        assertEquals(types(frames), List("scheduledTaskCreated"))
        assertEquals(saved.size, 1)
    }
  }

  test("user deadline rejects a past instant instead of creating an overdue reminder") {
    withRig { (c, res) =>
      val frame =
        s"""{"type":"createScheduledTask","sessionId":"s1","kind":"todo","content":"remind me","triggerAt":${now - 3600000L},"device":{"timeZone":"Asia/Tokyo"}}"""
      for
        frames <- send(c, "createScheduledTask", frame)
        saved <- res.scheduledTaskStore.loadTasks("s1")
      yield
        assertEquals(types(frames), List("error"))
        assertEquals(saved, Nil)
    }
  }

  test("user deadline rejects unsupported repeat instead of silently creating once") {
    withRig { (c, res) =>
      val frame =
        s"""{"type":"createScheduledTask","sessionId":"s1","kind":"todo","content":"remind me","triggerAt":${now + 3600000L},"repeat":"daily","device":{"timeZone":"Asia/Tokyo"}}"""
      for
        frames <- send(c, "createScheduledTask", frame)
        saved <- res.scheduledTaskStore.loadTasks("s1")
      yield
        assertEquals(types(frames), List("error"))
        assertEquals(saved, Nil)
    }
  }

  test("weekly user deadline rejects non-minute instant with a named error") {
    withRig { (c, res) =>
      val at = (now / 60000L + 60L) * 60000L + 1L
      val frame =
        s"""{"type":"createScheduledTask","sessionId":"s1","kind":"todo","content":"remind me","triggerAt":$at,"repeat":"weekly","device":{"timeZone":"Asia/Tokyo"}}"""
      for
        frames <- send(c, "createScheduledTask", frame)
        saved <- res.scheduledTaskStore.loadTasks("s1")
      yield
        assertEquals(types(frames), List("error"))
        assertEquals(frames.head.hcursor.get[String]("code").toOption, Some("weekly-requires-whole-minute"))
        assert(frames.head.hcursor.get[String]("message").toOption.exists(_.contains(at.toString)))
        assertEquals(saved, Nil)
    }
  }

  test("sourced user weekly deadline persists a weekly rule") {
    withRig { (c, res) =>
      val at = (now / 60000L + 60L) * 60000L
      val frame =
        s"""{"type":"createScheduledTask","sessionId":"s1","kind":"todo","content":"remind me","triggerAt":$at,"repeat":"weekly","device":{"timeZone":"Asia/Tokyo"}}"""
      for
        frames <- send(c, "createScheduledTask", frame)
        saved <- res.scheduledTaskStore.loadTasks("s1")
      yield
        assertEquals(types(frames), List("scheduledTaskCreated"))
        val due = saved.head.due.get.asJson.hcursor
        assertEquals(due.get[String]("type").toOption, Some("weekly"))
        assertEquals(due.get[String]("zoneId").toOption, Some("Asia/Tokyo"))
        assertEquals(saved.head.nextDueAt, Some(at))
    }
  }

  test("user create retry rejects a changed reminder deadline") {
    withRig { (c, res) =>
      val id = "a2b4c6d8-1234-4abc-8def-123456789abc"
      def frame(at: Long) =
        s"""{"type":"createScheduledTask","sessionId":"s1","requestId":"$id","kind":"todo","content":"remind me","triggerAt":$at,"device":{"timeZone":"Asia/Tokyo"}}"""
      for
        first <- send(c, "createScheduledTask", frame(now + 3600000L))
        retry <- send(c, "createScheduledTask", frame(now + 7200000L))
        saved <- res.scheduledTaskStore.loadTasks("s1")
      yield
        assertEquals(types(first), List("scheduledTaskCreated"))
        assertEquals(types(retry), List("error"))
        assertEquals(saved.size, 1)
        assertEquals(saved.head.nextDueAt, Some(now + 3600000L))
    }
  }

  test("sourced todo due persists its instant and device region without an invented offset") {
    withRig { (c, res) =>
      val at = now + 3600000L
      val frame =
        s"""{"type":"createScheduledTask","sessionId":"s1","kind":"todo","content":"remind me","triggerAt":$at,"device":{"timeZone":"Asia/Tokyo"}}"""
      for
        frames <- send(c, "createScheduledTask", frame)
        saved <- res.scheduledTaskStore.loadTasks("s1")
      yield
        assertEquals(types(frames), List("scheduledTaskCreated"))
        assertEquals(saved.size, 1)
        val due = saved.head.asJson.hcursor.downField("due")
        assertEquals(due.get[Long]("dueAt").toOption, Some(at))
        assertEquals(due.get[String]("zoneId").toOption, Some("Asia/Tokyo"))
        assert(due.downField("originalOffset").focus.forall(_.isNull))
        assertEquals(saved.head.nextDueAt, Some(at))
    }
  }

  test("todo due creation without device provenance requests clarification") {
    withRig { (c, res) =>
      val frame =
        s"""{"type":"createScheduledTask","sessionId":"s1","kind":"todo","content":"remind me","triggerAt":${now + 3600000L}}"""
      for
        frames <- send(c, "createScheduledTask", frame)
        saved <- res.scheduledTaskStore.loadTasks("s1")
      yield
        assertEquals(types(frames), List("error"))
        assert(frames.head.hcursor.get[String]("message").toOption.exists(_.toLowerCase.contains("clarif")))
        assertEquals(saved, Nil)
    }
  }

  test("① createScheduledTask(kind=todo, priority=7) ⇒ 落库 3（钳位）+ created 帧带三键") {
    withRig { (c, res) =>
      for
        frames <- send(
          c,
          "createScheduledTask",
          """{"type":"createScheduledTask","sessionId":"s1","kind":"todo","content":"买牛奶","priority":7}"""
        )
        onDisk <- res.scheduledTaskStore.loadTasks("s1")
      yield
        assertEquals(types(frames), List("scheduledTaskCreated"))
        assertEquals(onDisk.length, 1)
        assertEquals(onDisk.head.due, None)
        assertEquals(onDisk.head.priority, 3, "越界 priority 钳位到 3 后落库")
        val task = rowOf(frames)
        assertEquals(task.hcursor.get[Int]("priority").toOption, Some(3), "created 帧回带 priority")
        assertEquals(task.hcursor.get[Boolean]("completed").toOption, Some(false))
        assert(task.hcursor.downField("completedAt").focus.contains(Json.Null), "未完成 ⇒ completedAt:null")
        // 存量键一个不少（老前端零感知）
        assert(task.hcursor.downField("id").focus.isDefined)
        assert(task.hcursor.downField("project").focus.isDefined)
    }
  }

  test("FDC-SCN-006 same-name user creates append independent records") {
    withRig { (c, res) =>
      val frame = """{"type":"createScheduledTask","sessionId":"s1","kind":"todo","name":"same","content":"first"}"""
      for
        first <- send(c, "createScheduledTask", frame)
        second <- send(c, "createScheduledTask", frame.replace("first", "second"))
        rows <- res.scheduledTaskStore.loadTasks("s1")
      yield
        assertEquals(rows.length, 2)
        assertEquals(rows.map(_.id).distinct.length, 2)
        assertEquals(rows.map(_.content).toSet, Set("first", "second"))
        assert(rows.forall(_.source.contains("user")))
        assertEquals(types(first), List("scheduledTaskCreated"))
        assertEquals(types(second), List("scheduledTaskCreated"))
    }
  }

  test("FTI-SCN-007 correlated create retry returns same durable row and rejects identity collision") {
    withRig { (c, res) =>
      val id = "b642c22a-e761-48c2-9f29-4237263bc973"
      val frame =
        s"""{"type":"createScheduledTask","sessionId":"s1","kind":"todo","name":"same","content":"first","requestId":"$id"}"""
      for
        first <- send(c, "createScheduledTask", frame)
        second <- send(c, "createScheduledTask", frame)
        conflict <- send(c, "createScheduledTask", frame.replace("first", "different"))
        rows <- res.scheduledTaskStore.loadTasks("s1")
      yield
        assertEquals(types(first), List("scheduledTaskCreated"))
        assertEquals(types(second), List("scheduledTaskCreated"))
        assertEquals(types(conflict), List("error"))
        assertEquals(rows.size, 1)
        assertEquals(rows.head.content, "first")
        assertEquals(rowOf(first).hcursor.get[String]("id").toOption, Some(id))
        assertEquals(rowOf(second).hcursor.get[String]("id").toOption, Some(id))
        assertEquals(conflict.head.hcursor.get[String]("requestId").toOption, Some(id))
    }
  }

  test("FDC-SCN-026 a retry after completion reports the stored completed state") {
    withRig { (c, res) =>
      val id = "c9d1e2f3-a4b5-4c6d-8e7f-1029384756ab"
      val frame =
        s"""{"type":"createScheduledTask","sessionId":"s1","kind":"todo","name":"same","content":"first","requestId":"$id"}"""
      for
        _ <- send(c, "createScheduledTask", frame)
        _ <- res.scheduledTaskStore.updateTask("s1", id)(_.copy(completedAt = Some(1234L)))
        retry <- send(c, "createScheduledTask", frame)
        rows <- res.scheduledTaskStore.loadTasks("s1")
      yield
        assertEquals(types(retry), List("scheduledTaskCreated"))
        val task = rowOf(retry)
        assertEquals(task.hcursor.get[String]("id").toOption, Some(id))
        assertEquals(
          task.hcursor.get[Boolean]("completed").toOption,
          Some(true),
          "the receipt must not replay the request's initial completed=false"
        )
        assertEquals(task.hcursor.get[Long]("completedAt").toOption, Some(1234L))
        assertEquals(rows.head.completedAt, Some(1234L), "the durable row is unchanged by the retry")
      end for
    }
  }

  test("recurring task fires and list serializes its real last-fired timestamp") {
    withRig { (c, res) =>
      val task = ScheduledTask.create("s1", "recurring", System.currentTimeMillis() - 60000L, None, Some("daily"), None)
      val service = new nebflow.core.scheduler.ScheduledTaskService(
        dispatcher = null,
        taskStore = res.scheduledTaskStore,
        routeToAgent = (_, _) => IO.unit,
        broadcast = _ => IO.unit,
        sessionStore = res.sessionStore
      )
      for
        _ <- res.scheduledTaskStore.addTask(task)
        fiber <- service.start().start
        _ <- fiber.joinWithNever.timeout(scala.concurrent.duration.DurationInt(2).seconds).attempt
        _ <- fiber.cancel
        rows <- res.scheduledTaskStore.loadTasks("s1")
        frames <- send(c, "listScheduledTasks", """{"type":"listScheduledTasks","sessionId":"s1"}""")
      yield
        val fired = rows.find(_.id == task.id).flatMap(_.lastFiredAt)
        assert(fired.isDefined, "scheduler must fire and persist the recurring task")
        val listed = frames.head.hcursor.downField("tasks").as[List[Json]].toOption.get
        val row = listed.find(_.hcursor.get[String]("id").toOption.contains(task.id)).get
        assertEquals(row.hcursor.get[Long]("lastTriggered").toOption, fired)
    }
  }

  // ==================================================================
  // ② list scope:all：字段 / 排序 / 已完成过滤 / includeCompleted opt-in
  // ==================================================================

  test("② listScheduledTasks scope:all：默认不含已完成；排序 priority 降序 → triggerAt 升序") {
    withRig { (c, res) =>
      for
        _ <- res.scheduledTaskStore.addTask(todo("low", triggerAt = 200L, priority = 1))
        _ <- res.scheduledTaskStore.addTask(todo("high-late", triggerAt = 900L, priority = 3))
        _ <- res.scheduledTaskStore.addTask(todo("high-early", triggerAt = 500L, priority = 3))
        _ <- res.scheduledTaskStore.addTask(todo("done", triggerAt = 100L, priority = 3, completedAt = Some(now)))
        def_ <- send(c, "listScheduledTasks", """{"type":"listScheduledTasks","sessionId":"s1","scope":"all"}""")
        all <- send(
          c,
          "listScheduledTasks",
          """{"type":"listScheduledTasks","sessionId":"s1","scope":"all","includeCompleted":true}"""
        )
      yield
        val defRows = def_.head.hcursor.downField("tasks").as[List[Json]].getOrElse(Nil)
        val ids = defRows.flatMap(_.hcursor.get[String]("id").toOption)
        assertEquals(ids, List("high-early", "high-late", "low"), "默认面：已完成剔除；同 priority 按 triggerAt 升序")
        assertEquals(def_.head.hcursor.get[Boolean]("includeCompleted").toOption, Some(false))
        // 行字段（三个新增键，纯增量）
        val row = defRows.head
        assertEquals(row.hcursor.get[Int]("priority").toOption, Some(3))
        assertEquals(row.hcursor.get[Boolean]("completed").toOption, Some(false))
        assert(row.hcursor.downField("completedAt").focus.contains(Json.Null))
        assertEquals(row.hcursor.get[String]("sessionId").toOption, Some("s1"))
        assert(row.hcursor.downField("project").focus.contains(Json.Null))
        assert(row.hcursor.downField("creator").focus.contains(Json.Null))
        // opt-in 面：已完成殿后返回
        val allRows = all.head.hcursor.downField("tasks").as[List[Json]].getOrElse(Nil)
        assertEquals(
          allRows.flatMap(_.hcursor.get[String]("id").toOption),
          List("high-early", "high-late", "low", "done"),
          "includeCompleted:true ⇒ 已完成行殿后返回"
        )
        assertEquals(all.head.hcursor.get[Boolean]("includeCompleted").toOption, Some(true))
        val doneRow = allRows.last
        assertEquals(doneRow.hcursor.get[Boolean]("completed").toOption, Some(true))
        assert(doneRow.hcursor.get[Long]("completedAt").toOption.isDefined, "已完成行带完成时刻")
    }
  }

  // ==================================================================
  // ③ completeTodo = 软删 + DoneRecord + 新老帧双发
  // ==================================================================

  test("decision payload round trips in list and cannot be completed without answer support") {
    withRig { (c, res) =>
      // 待办数据模型批（2026-11-18）：options 由裸字符串升级为结构化 DecisionOption
      // （title 必填、可选 media 叠卡）。
      val decision = nebflow.core.scheduler.TodoDecision(
        question = "Choose",
        options = List(
          nebflow.core.scheduler.DecisionOption(id = "o1", title = "A"),
          nebflow.core.scheduler.DecisionOption(id = "o2", title = "B")
        )
      )
      for
        _ <- res.scheduledTaskStore.addTask(todo("decision-1").copy(decision = Some(decision)))
        listed <- send(c, "listScheduledTasks", """{"type":"listScheduledTasks","sessionId":"s1","scope":"all"}""")
        frames <- send(c, "completeTodo", """{"type":"completeTodo","sessionId":"s1","id":"decision-1"}""")
        retry <- send(c, "completeTodo", """{"type":"completeTodo","sessionId":"s1","id":"decision-1"}""")
        onDisk <- res.scheduledTaskStore.loadTasks("s1")
        done <- res.doneRecordStore.loadAll
      yield
        val rows = listed.head.hcursor.downField("tasks").focus.flatMap(_.asArray).getOrElse(Vector.empty)
        assertEquals(rows.head.hcursor.downField("decision").get[String]("question").toOption, Some("Choose"))
        // 待办数据模型批：三面判定由服务端下发（reminder/todo/task/engine_mirror）。
        assert(
          rows.head.hcursor.get[String]("todoClass").toOption.exists(Set("reminder", "todo", "task", "engine_mirror")),
          "列表行必须带 todoClass（服务端判定单点）"
        )
        assertEquals(types(frames), List("error"))
        assertEquals(types(retry), List("error"))
        assertEquals(onDisk.head.decision, Some(decision))
        assertEquals(onDisk.head.completedAt, None)
        assertEquals(done.length, 0)
      end for
    }
  }

  test("③ completeTodo：行未物删（completedAt 置位）、DoneRecord 一条 via:ws、新帧与老帧同发") {
    withRig { (c, res) =>
      for
        _ <- res.scheduledTaskStore.addTask(todo("t1", priority = 2))
        frames <- send(c, "completeTodo", """{"type":"completeTodo","sessionId":"s1","id":"t1"}""")
        onDisk <- res.scheduledTaskStore.loadTasks("s1")
        done <- res.doneRecordStore.loadAll
        open <- res.scheduledTaskStore.getAllTodos
      yield
        assertEquals(
          types(frames),
          List("scheduledTaskCompleted", "scheduledTaskDeleted"),
          "新帧 scheduledTaskCompleted + 老帧 scheduledTaskDeleted 双发（老前端零改动）"
        )
        val completedFrame = frames.head
        assertEquals(completedFrame.hcursor.get[String]("id").toOption, Some("t1"))
        assert(completedFrame.hcursor.get[Long]("completedAt").toOption.isDefined, "completed 帧带完成时刻")
        assertEquals(rowOf(frames).hcursor.get[Boolean]("completed").toOption, Some(true))
        // 老帧逐字沿用原形（id + sessionId）
        assertEquals(frames(1).hcursor.get[String]("id").toOption, Some("t1"))
        assertEquals(frames(1).hcursor.get[String]("sessionId").toOption, Some("s1"))
        // 真源：行还在，completedAt 置位
        assertEquals(onDisk.length, 1, "软删：行未被物理删除（可一键回退）")
        assert(onDisk.head.completedAt.isDefined, "completedAt 置位")
        // 周报数据源：一条 ws 痕
        assertEquals(done.length, 1)
        assertEquals(done.head.taskId, "t1")
        assertEquals(done.head.via, DoneRecord.ViaWs)
        // 收件箱默认面：已完成不进
        assertEquals(open, Nil)
    }
  }

  test("③ completeTodo 幂等：重复打卡不重复写 done 痕、不改首次完成时刻") {
    withRig { (c, res) =>
      for
        _ <- res.scheduledTaskStore.addTask(todo("t1"))
        _ <- send(c, "completeTodo", """{"type":"completeTodo","sessionId":"s1","id":"t1"}""")
        first <- res.scheduledTaskStore.loadTasks("s1").map(_.head.completedAt)
        _ <- send(c, "completeTodo", """{"type":"completeTodo","sessionId":"s1","id":"t1"}""")
        done <- res.doneRecordStore.loadAll
        second <- res.scheduledTaskStore.loadTasks("s1").map(_.head.completedAt)
      yield
        assertEquals(done.length, 1, "重复打卡不虚涨周报（DoneRecord 只一条）")
        assertEquals(first, second, "完成时刻沿用首次读数")
    }
  }

  // ==================================================================
  // ④ uncompleteTodo：清完成态 + via:undo + 幂等
  // ==================================================================

  test("④ uncompleteTodo：completedAt 清空、追加 via:undo 反向事件、广播 updated（completed:false）") {
    withRig { (c, res) =>
      for
        _ <- res.scheduledTaskStore.addTask(todo("t1", completedAt = Some(now - 5_000L)))
        _ <- res.doneRecordStore.record(DoneRecord("t1", None, "待办 t1", "s1", now - 5_000L, DoneRecord.ViaWs))
        frames <- send(c, "uncompleteTodo", """{"type":"uncompleteTodo","sessionId":"s1","id":"t1"}""")
        onDisk <- res.scheduledTaskStore.loadTasks("s1")
        done <- res.doneRecordStore.loadAll
        back <- res.scheduledTaskStore.getAllTodos
      yield
        assertEquals(types(frames), List("scheduledTaskUpdated"))
        val task = rowOf(frames)
        assertEquals(task.hcursor.get[Boolean]("completed").toOption, Some(false))
        assert(task.hcursor.downField("completedAt").focus.contains(Json.Null), "取消完成 ⇒ completedAt:null")
        assertEquals(onDisk.length, 1, "取消完成不产生新行")
        assertEquals(onDisk.head.completedAt, None)
        assertEquals(done.map(_.via), List(DoneRecord.ViaWs, DoneRecord.ViaUndo), "只增不改：加一条 undo 反向事件")
        assertEquals(done.last.taskId, "t1")
        assertEquals(back.map(_.id), List("t1"), "取消完成后重回收件箱默认面")
    }
  }

  test("④ uncompleteTodo 幂等：本来就未完成 ⇒ 不写 undo 痕，仍回 updated 收敛") {
    withRig { (c, res) =>
      for
        _ <- res.scheduledTaskStore.addTask(todo("t1"))
        frames <- send(c, "uncompleteTodo", """{"type":"uncompleteTodo","sessionId":"s1","id":"t1"}""")
        done <- res.doneRecordStore.loadAll
      yield
        assertEquals(types(frames), List("scheduledTaskUpdated"))
        assertEquals(done, Nil, "幂等：无完成痕可抵销时不写 undo")
    }
  }

  // ==================================================================
  // ⑤ deleteScheduledTask 语义不变（物理删）
  // ==================================================================

  test("⑤ deleteScheduledTask 仍物理删（帧 scheduledTaskDeleted，库里零行）") {
    withRig { (c, res) =>
      for
        _ <- res.scheduledTaskStore.addTask(todo("t1"))
        frames <- send(c, "deleteScheduledTask", """{"type":"deleteScheduledTask","sessionId":"s1","id":"t1"}""")
        onDisk <- res.scheduledTaskStore.loadTasks("s1")
      yield
        assertEquals(types(frames), List("scheduledTaskDeleted"))
        assertEquals(onDisk, Nil, "删除 = 物理删（与完成区分：完成是软删）")
    }
  }

  // ==================================================================
  // ⑥ updateScheduledTask 收 priority（定时任务面无副作用）
  // ==================================================================

  test("⑥ updateScheduledTask {priority:2}：待办落库并广播全量行；定时任务面 priority 无效") {
    withRig { (c, res) =>
      for
        _ <- res.scheduledTaskStore.addTask(todo("t1"))
        _ <- res.scheduledTaskStore.addTask(
          ScheduledTask(
            id = "task1",
            sessionId = "s1",
            content = "例行",
            triggerAt = now + 3_600_000L,
            createdAt = 1_000L
          )
        )
        frames <- send(
          c,
          "updateScheduledTask",
          """{"type":"updateScheduledTask","sessionId":"s1","id":"t1","priority":2}"""
        )
        onDisk <- res.scheduledTaskStore.loadTasks("s1")
        taskFrames <- send(
          c,
          "updateScheduledTask",
          """{"type":"updateScheduledTask","sessionId":"s1","id":"task1","priority":3}"""
        )
        taskOnDisk <- res.scheduledTaskStore.loadTasks("s1")
      yield
        assertEquals(types(frames), List("scheduledTaskUpdated"))
        assertEquals(onDisk.find(_.id == "t1").map(_.priority), Some(2), "priority patch 落库")
        assertEquals(rowOf(frames).hcursor.get[Int]("priority").toOption, Some(2))
        // 编译断言：广播行与 list 行同形（全量键）
        assert(rowOf(frames).hcursor.downField("completedAt").focus.isDefined)
        assertEquals(types(taskFrames), List("scheduledTaskUpdated"))
        assertEquals(
          taskOnDisk.find(_.id == "task1").map(_.priority),
          Some(0),
          "定时任务面 priority 恒 0（语义零改动）"
        )
    }
  }

  // ==================================================================
  // ⑦ 已完成 todo 不被触发（跨层收口：帧完成 → 触发面零候选）
  // ==================================================================

  test("⑦ completeTodo 后：该 todo 不出现在浮出候选（scheduler 触发面硬闸）") {
    withRig { (c, res) =>
      for
        _ <- res.scheduledTaskStore.addTask(todo("t1", triggerAt = past))
        before <- res.scheduledTaskStore.getAllDueTodos
        _ <- send(c, "completeTodo", """{"type":"completeTodo","sessionId":"s1","id":"t1"}""")
        after <- res.scheduledTaskStore.getAllDueTodos
        pending <- res.scheduledTaskStore.getAllPendingTasks
      yield
        assertEquals(before.map(_.id), List("t1"), "完成前到期待办在浮出面")
        assertEquals(after, Nil, "完成后同一读口零候选 ⇒ 绝不被 ScheduledTaskActor 触发")
        assertEquals(pending, Nil)
    }
  }

end TodoUnifyFramesSpec
