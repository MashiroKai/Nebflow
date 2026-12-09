package nebflow.core.scheduler

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import io.circe.Json
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.agent.SharedResources
import nebflow.core.compact.HistoryArchiver
import nebflow.core.eventtask.{EventTaskKind, EventTaskSource}
import nebflow.core.task.FileTaskStore
import nebflow.core.tools.{FileLockManager, ScheduleTool, ToolContext, ToolError}
import nebflow.llm.ModelCandidate
import nebflow.shared.ThinkingConfig

/**
 * 待办数据模型与命名规范批（2026-11-18 作者令）**行为闸**。
 *
 * 作者原话（逐字）：「1.是把定时任务融合到这里面 2.是我创建的叫提醒 是给我自己用的
 * 3.你创建的是待办和定时任务 然后需要决策的是待办 然后每个待办必须要有选项」；
 * 17:52 追加：「……要能填充图片和视频 并且支持多张叠卡显示 …… 然后这个也可以给待办应用上」。
 *
 * 本 spec 钉死四组：
 *  ① 三面判定（[[TodoTaxonomy.classify]]）——提醒/待办/定时任务/镜像的判定依据
 *     = kind + source，单点；
 *  ② **「无选项的待办创建必须被拒」**（本批主线红点）——写侧（`Schedule` 工具面，
 *     source="tool" ⇒ 待办）返回 Left 且**零落库**；带选项则成功且选项落库；
 *  ③ 媒体形态——选项可挂 0 张（合法）、多张（叠卡）、非法 kind/ref/refType 被拒；
 *  ④ 归一化——空白选项 id 补齐、title 为空的选项被丢弃（手改文件防线）。
 *
 * EventTask 迁移（69ea698b2，2026-12-02）后契约更新：agent 工具面**不再提供待办写
 * 入口**（待办 = 纯面向人管理，仅界面可增改）——工具面 kind=todo **一律** Left 且零落库；
 * 时区语义的活性覆盖迁至 WS 写侧（TodoUnifyFramesSpec）与本 spec 的 edit
 * creationZone 两测；`validateCreate`/`decodeDecision`/`normalizeDecision` 的
 * 单元闸保持原位（WS 写侧仍在用）。
 *
 * 破坏本闸的办法（自证检测力）：删掉 `ScheduleTool.call` 里 kind=todo 的
 * 「纯面向人管理」短路 ⇒ ② 的端到端测立即红。
 */
class TodoTaxonomySpec extends CatsEffectSuite:

  private val tempRoot: os.Path = os.pwd / "target" / "test-todo-taxonomy"
  private val taskStore = new ScheduledTaskStore(tempRoot / "scheduled-tasks")
  private val eventTaskStore = new nebflow.core.eventtask.EventTaskStore(tempRoot / "event-tasks")

  private def reset(): IO[Unit] =
    IO.delay { if os.exists(tempRoot) then os.remove.all(tempRoot) } *>
      IO.delay { os.makeDir.all(tempRoot / "scheduled-tasks") }

  // ------------------------------------------------------------------
  // ① 三面判定
  // ------------------------------------------------------------------

  test("① 判定：kind=todo + source=user ⇒ 提醒（作者自建，选项不必备）"):
    assertEquals(TodoTaxonomy.classify(Some("todo"), Some("user")), TodoClass.Reminder)
    assert(!TodoTaxonomy.requiresOptions(TodoClass.Reminder))
    assertEquals(TodoClass.wire(TodoClass.Reminder), "reminder")
    assertEquals(TodoClass.zhLabel(TodoClass.Reminder), "提醒")

  test("① 判定：kind=todo + source=tool ⇒ 待办（agent 派发，选项必备）"):
    assertEquals(TodoTaxonomy.classify(Some("todo"), Some("tool")), TodoClass.Todo)
    assert(TodoTaxonomy.requiresOptions(TodoClass.Todo))
    assertEquals(TodoClass.wire(TodoClass.Todo), "todo")
    assertEquals(TodoClass.zhLabel(TodoClass.Todo), "待办")

  test("① 判定：kind=todo + source 缺省/未知 ⇒ 待办（缺 source 视为非作者自建）"):
    assertEquals(TodoTaxonomy.classify(Some("todo"), None), TodoClass.Todo)
    assertEquals(TodoTaxonomy.classify(Some("todo"), Some("whatever")), TodoClass.Todo)
    assertEquals(TodoTaxonomy.classify(Some("TODO"), Some("USER")), TodoClass.Reminder, "大小写归一")

  test("① 判定：kind=todo + source=engine ⇒ 引擎镜像（用户面仍显示「待办」）"):
    assertEquals(TodoTaxonomy.classify(Some("todo"), Some("engine")), TodoClass.EngineMirror)
    assert(!TodoTaxonomy.requiresOptions(TodoClass.EngineMirror))
    assertEquals(TodoClass.zhLabel(TodoClass.EngineMirror), "待办")

  test("① 判定：kind≠todo（含 None / \"task\" / 垃圾值）⇒ 定时任务"):
    assertEquals(TodoTaxonomy.classify(None, Some("tool")), TodoClass.ScheduledTask)
    assertEquals(TodoTaxonomy.classify(Some("task"), Some("tool")), TodoClass.ScheduledTask)
    assertEquals(TodoTaxonomy.classify(Some("nonsense"), None), TodoClass.ScheduledTask)
    assert(!TodoTaxonomy.requiresOptions(TodoClass.ScheduledTask))

  test("① 判定：ScheduledTask 实例直读（kind+source 双字段）"):
    val t = ScheduledTask.create("s1", "x", 1L).copy(source = Some("tool"))
    assertEquals(TodoTaxonomy.classify(t), TodoClass.ScheduledTask)

  // ------------------------------------------------------------------
  // ② 校验（写侧拒绝面）
  // ------------------------------------------------------------------

  test("② 待办无 decision ⇒ TODO_OPTIONS_REQUIRED"):
    val res = TodoTaxonomy.validateCreate(Some("todo"), Some("tool"), None)
    res match
      case Left(v) =>
        assertEquals(v.code, TodoTaxonomy.Codes.OptionsRequired)
        assert(v.message.contains("TODO_OPTIONS_REQUIRED"), "错误串必须带码（可机读）")
        assert(v.message.contains("提醒"), "错误串必须给可行动出路（这是提醒就去提醒入口）")
      case Right(_) => fail("无选项的待办必须被拒")

  test("② 待办 decision 在场但 options 为空 ⇒ 同样被拒"):
    val res = TodoTaxonomy.validateCreate(Some("todo"), Some("tool"), Some(TodoDecision(question = "q")))
    assert(res.isLeft, s"空 options 必须被拒，实得 $res")
    assertEquals(res.left.toOption.get.code, TodoTaxonomy.Codes.OptionsRequired)

  test("② 提醒无 decision ⇒ 放行（作者自建不必备选项）"):
    assertEquals(TodoTaxonomy.validateCreate(Some("todo"), Some("user"), None), Right(()))

  test("② 定时任务无 decision ⇒ 放行"):
    assertEquals(TodoTaxonomy.validateCreate(None, Some("tool"), None), Right(()))
    assertEquals(TodoTaxonomy.validateCreate(Some("task"), Some("tool"), None), Right(()))

  test("② 待办带 ≥1 选项 ⇒ 放行"):
    val d = TodoDecision(question = "选哪个", options = List(DecisionOption(id = "o1", title = "合并")))
    assertEquals(TodoTaxonomy.validateCreate(Some("todo"), Some("tool"), Some(d)), Right(()))

  test("② 选项 title 空白 ⇒ TODO_OPTION_TITLE_REQUIRED"):
    val d = TodoDecision(options = List(DecisionOption(id = "o1", title = "  ")))
    val res = TodoTaxonomy.validateCreate(Some("todo"), Some("tool"), Some(d))
    assertEquals(res.left.toOption.map(_.code), Some(TodoTaxonomy.Codes.OptionTitleRequired))

  test("② 选项条数超上限 ⇒ TODO_OPTION_LIMIT"):
    val d = TodoDecision(options = (1 to TodoTaxonomy.MaxOptions + 1).toList.map(i => DecisionOption(s"o$i", s"t$i")))
    val res = TodoTaxonomy.validateCreate(None, Some("tool"), Some(d))
    assertEquals(res.left.toOption.map(_.code), Some(TodoTaxonomy.Codes.OptionLimit))

  // ------------------------------------------------------------------
  // ③ 媒体（17:52 追加令）
  // ------------------------------------------------------------------

  test("③ 选项可无媒体（合法形态，媒体可选）"):
    val d = TodoDecision(options = List(DecisionOption(id = "o1", title = "不带图")))
    assertEquals(TodoTaxonomy.validateCreate(Some("todo"), Some("tool"), Some(d)), Right(()))

  test("③ 一个选项可挂多张媒体（叠卡）"):
    val d = TodoDecision(options =
      List(
        DecisionOption(
          id = "o1",
          title = "看截图再定",
          media = List(
            DecisionMedia(
              DecisionMedia.KindImage,
              ref = "att-1",
              refType = DecisionMedia.RefAttachment,
              role = Some("cover")
            ),
            DecisionMedia(DecisionMedia.KindImage, ref = "att-2", refType = DecisionMedia.RefAttachment),
            DecisionMedia(
              DecisionMedia.KindVideo,
              ref = "/tmp/clip.mp4",
              refType = DecisionMedia.RefPath,
              durationMs = Some(3200)
            )
          )
        )
      )
    )
    assertEquals(TodoTaxonomy.validateCreate(Some("todo"), Some("tool"), Some(d)), Right(()))

  test("③ 媒体 kind 非法 ⇒ TODO_MEDIA_KIND"):
    val d = TodoDecision(options =
      List(DecisionOption("o1", "t", media = List(DecisionMedia("audio", "x", DecisionMedia.RefUrl))))
    )
    assertEquals(
      TodoTaxonomy.validateCreate(None, Some("tool"), Some(d)).left.toOption.map(_.code),
      Some(TodoTaxonomy.Codes.MediaKind)
    )

  test("③ 媒体 ref 空白 ⇒ TODO_MEDIA_REF"):
    val d = TodoDecision(options =
      List(DecisionOption("o1", "t", media = List(DecisionMedia(DecisionMedia.KindImage, "  ", DecisionMedia.RefUrl))))
    )
    assertEquals(
      TodoTaxonomy.validateCreate(None, Some("tool"), Some(d)).left.toOption.map(_.code),
      Some(TodoTaxonomy.Codes.MediaRef)
    )

  test("③ 媒体 refType 非法 ⇒ TODO_MEDIA_REF_TYPE"):
    val d = TodoDecision(options =
      List(DecisionOption("o1", "t", media = List(DecisionMedia(DecisionMedia.KindImage, "x", "ftp"))))
    )
    assertEquals(
      TodoTaxonomy.validateCreate(None, Some("tool"), Some(d)).left.toOption.map(_.code),
      Some(TodoTaxonomy.Codes.MediaRefType)
    )

  test("③ 媒体 validator 不校验可达性（外链 404/路径不存在都放行）"):
    val d = TodoDecision(options =
      List(
        DecisionOption(
          "o1",
          "t",
          media = List(DecisionMedia(DecisionMedia.KindImage, "https://example.invalid/nope.png", DecisionMedia.RefUrl))
        )
      )
    )
    assertEquals(TodoTaxonomy.validateCreate(None, Some("tool"), Some(d)), Right(()))

  test("③ decision JSON 在场但解不出 ⇒ TODO_DECISION_MALFORMED（不是「没写」）"):
    val bad = Json.obj("decision" -> Json.obj("options" -> Json.arr(Json.fromString("o1"))))
    assertEquals(TodoTaxonomy.decodeDecision(bad).left.toOption.map(_.code), Some(TodoTaxonomy.Codes.DecisionMalformed))

  test("③ decision 缺席/null ⇒ Right(None)（合法缺席）"):
    assertEquals(TodoTaxonomy.decodeDecision(Json.obj()), Right(None))
    assertEquals(TodoTaxonomy.decodeDecision(Json.obj("decision" -> Json.Null)), Right(None))

  // ------------------------------------------------------------------
  // ④ 归一化
  // ------------------------------------------------------------------

  test("④ 归一化：空白 id 按位置补、title 空白选项被丢弃、空白可选串归 None"):
    val d = TodoDecision(
      question = "  q  ",
      options = List(
        DecisionOption(
          id = "",
          title = " 第一条 ",
          detail = Some("  "),
          media = List(DecisionMedia(DecisionMedia.KindImage, " a ", DecisionMedia.RefAttachment))
        ),
        DecisionOption(id = "kept", title = "   ", media = Nil)
      )
    )
    val n = TodoTaxonomy.normalizeDecision(d)
    assertEquals(n.question, "q")
    assertEquals(n.options.size, 1)
    assertEquals(n.options.head.id, "o1")
    assertEquals(n.options.head.title, "第一条")
    assertEquals(n.options.head.detail, None)
    assertEquals(n.options.head.media.head.ref, "a")

  // ------------------------------------------------------------------
  // ② 端到端（真写路径）：工具面 kind=todo —— EventTask 迁移后**一律拒**
  // （待办 = 纯面向人管理，仅界面可增改）。各 tz 输入形态保留为「拒绝对输入形态
  // 不敏感」的契约覆盖；时区语义的活性覆盖迁至 WS 写侧（TodoUnifyFramesSpec）、
  // 本 spec 的 edit creationZone 两测、以及 TodoDuePersistenceSpec。
  // ------------------------------------------------------------------

  private def assertTodoCreateClosed(input: Json, ctx: ToolContext): IO[Unit] =
    for
      result <- ScheduleTool.call(input.asObject.get, ctx)
      stored <- taskStore.getAllTodos
    yield
      assert(result.isLeft, s"工具面 kind=todo 一律拒（纯面向人管理），实得 $result")
      assert(
        result.left.toOption.get.message.contains("纯面向人管理"),
        s"拒绝串必须声明纯面向人管理契约，实得：${result.left.toOption.get.message}"
      )
      assertEquals(stored, Nil, "被拒的创建不得落库")

  test("explicitly sourceless tool turn is closed too — a recent device report no longer creates todos"):
    val decision = Json.obj("options" -> Json.arr(Json.obj("id" -> "a".asJson, "title" -> "yes".asJson)))
    val input = Json.obj(
      "kind" -> "todo".asJson,
      "content" -> "remind".asJson,
      "decision" -> decision,
      "triggerAt" -> "2035-01-01T09:00".asJson
    )
    val report = DeviceZoneReport("browser:test", "Asia/Tokyo", 123L, "takeoverIdentify")
    reset() *> assertTodoCreateClosed(
      input,
      mkCtx().copy(recentDeviceZone = Some(report), deviceZoneFallbackAllowed = true)
    )

  test("tool offset with explicit region is closed like any other todo create"):
    val decision = Json.obj("options" -> Json.arr(Json.obj("id" -> "a".asJson, "title" -> "yes".asJson)))
    val input = Json.obj(
      "kind" -> "todo".asJson,
      "content" -> "remind".asJson,
      "decision" -> decision,
      "triggerAt" -> "2035-01-01T09:00:00+08:00[Europe/Paris]".asJson
    )
    reset() *> assertTodoCreateClosed(input, mkCtx())

  test("tool weekly todo persist request is closed — weekly rules belong to the interface"):
    val decision = Json.obj("options" -> Json.arr(Json.obj("id" -> "a".asJson, "title" -> "yes".asJson)))
    val input = Json.obj(
      "kind" -> "todo".asJson,
      "content" -> "remind".asJson,
      "decision" -> decision,
      "triggerAt" -> "2035-01-01T09:00".asJson,
      "repeat" -> "weekly".asJson
    )
    reset() *> assertTodoCreateClosed(input, mkCtx().copy(deviceZone = Some("Asia/Tokyo")))

  test("tool todo create stays closed through a DST overlap window"):
    val decision = Json.obj("options" -> Json.arr(Json.obj("id" -> "a".asJson, "title" -> "yes".asJson)))
    val input = Json.obj(
      "kind" -> "todo".asJson,
      "content" -> "remind".asJson,
      "decision" -> decision,
      "triggerAt" -> "2035-11-04T01:30".asJson
    )
    reset() *> assertTodoCreateClosed(input, mkCtx().copy(deviceZone = Some("America/New_York")))

  test("tool todo create stays closed through a DST gap window"):
    val decision = Json.obj("options" -> Json.arr(Json.obj("id" -> "a".asJson, "title" -> "yes".asJson)))
    val input = Json.obj(
      "kind" -> "todo".asJson,
      "content" -> "remind".asJson,
      "decision" -> decision,
      "triggerAt" -> "2035-03-11T02:30".asJson
    )
    reset() *> assertTodoCreateClosed(input, mkCtx().copy(deviceZone = Some("America/New_York")))

  test("tool todo relative tomorrow is closed — natural-language due belongs to the interface"):
    val decision = Json.obj("options" -> Json.arr(Json.obj("id" -> "a".asJson, "title" -> "yes".asJson)))
    val input = Json.obj(
      "kind" -> "todo".asJson,
      "content" -> "remind".asJson,
      "decision" -> decision,
      "triggerAt" -> "tomorrow at 09:00".asJson
    )
    reset() *> assertTodoCreateClosed(input, mkCtx().copy(deviceZone = Some("Asia/Tokyo")))

  test("tool todo create is closed regardless of zone availability (offset alone or with device region)"):
    val decision = Json.obj("options" -> Json.arr(Json.obj("id" -> "a".asJson, "title" -> "yes".asJson)))
    val input = Json.obj(
      "kind" -> "todo".asJson,
      "content" -> "remind".asJson,
      "decision" -> decision,
      "triggerAt" -> "2035-01-01T09:00:00+08:00".asJson
    )
    for
      _ <- reset()
      missing <- ScheduleTool.call(input.asObject.get, mkCtx())
      withZone <- ScheduleTool.call(input.asObject.get, mkCtx().copy(deviceZone = Some("Asia/Tokyo")))
      stored <- taskStore.getAllTodos
    yield
      assert(missing.isLeft, "an offset alone is not a creation region — and no todo write entry exists anyway")
      assert(withZone.isLeft, s"tool face has no todo write entry even with a device region: $withZone")
      assert(withZone.left.toOption.get.message.contains("纯面向人管理"))
      assertEquals(stored, Nil)

  test("tool todo explicit IANA zone is closed like any other todo create"):
    val decision = Json.obj("options" -> Json.arr(Json.obj("id" -> "a".asJson, "title" -> "yes".asJson)))
    val input = Json.obj(
      "kind" -> "todo".asJson,
      "content" -> "remind".asJson,
      "decision" -> decision,
      "triggerAt" -> "2035-01-01T09:00:00+01:00[Europe/Paris]".asJson
    )
    reset() *> assertTodoCreateClosed(input, mkCtx().copy(deviceZone = Some("Asia/Tokyo")))

  test("tool todo local due is closed — the device region no longer substitutes for a write entry"):
    val decision = Json.obj("options" -> Json.arr(Json.obj("id" -> "a".asJson, "title" -> "yes".asJson)))
    val input = Json.obj(
      "kind" -> "todo".asJson,
      "content" -> "remind".asJson,
      "decision" -> decision,
      "triggerAt" -> "2035-01-01T09:00".asJson
    )
    reset() *> assertTodoCreateClosed(input, mkCtx().copy(deviceZone = Some("Asia/Tokyo")))

  test("tool todo due without a region is closed — not even a clarification round-trip is offered"):
    val decision = Json.obj("options" -> Json.arr(Json.obj("id" -> "a".asJson, "title" -> "yes".asJson)))
    val input = Json.obj(
      "kind" -> "todo".asJson,
      "content" -> "remind".asJson,
      "decision" -> decision,
      "triggerAt" -> "2035-01-01T09:00".asJson
    )
    reset() *> assertTodoCreateClosed(input, mkCtx())

  private val wsSent = scala.collection.mutable.ListBuffer.empty[Json]

  private def mkCtx(): ToolContext =
    wsSent.clear()
    val sr = SharedResources(
      llm = null,
      dispatcher = null,
      sessionStore = null,
      projectRoot = os.pwd,
      thinkingConfigRef = cats.effect.Ref.unsafe[IO, ThinkingConfig](ThinkingConfig()),
      rateLimiter = null,
      fileChangeTracker = null,
      contextWindow = 100_000,
      agentLibrary = null,
      taskStore = FileTaskStore,
      historyArchiver = HistoryArchiver.fileSystem(os.temp.dir() / "todo-taxonomy-spec-archives"),
      fileLockManager = FileLockManager.create.unsafeRunSync(),
      sessionModelOverrides = cats.effect.Ref.unsafe[IO, Map[String, ModelCandidate]](Map.empty),
      providerRegistry = null,
      healthMonitor = null,
      actorSystem = null,
      voiceMutedRef = cats.effect.Ref.unsafe[IO, Boolean](false),
      scheduledTaskStore = taskStore,
      scheduledTaskService = None,
      eventTaskStore = eventTaskStore
    )
    ToolContext(
      projectRoot = "/tmp",
      sessionId = Some("s-taxonomy"),
      sharedResources = Some(sr),
      wsSend = Some(j => IO(wsSent += j).void)
    )

  end mkCtx

  private def callTool(input: Json): Either[ToolError, String] =
    ScheduleTool.call(input.asObject.get, mkCtx()).unsafeRunSync()

  test("Schedule zone correction rejects mixed content without partial changes"):
    val at = java.time.Instant.parse("2035-01-01T09:00:00Z").toEpochMilli
    val task = ScheduledTask(
      id = "mixed-zone",
      sessionId = "s1",
      content = "original",
      triggerAt = at,
      createdAt = 1L,
      kind = Some(ScheduledTask.KindTodo),
      due = Some(TodoDue.Once(at, "Europe/London", "2035-01-01T09:00", None)),
      nextDueAt = Some(at)
    )
    val input = Json.obj(
      "action" -> "edit".asJson,
      "id" -> task.id.asJson,
      "creationZone" -> "Asia/Tokyo".asJson,
      "content" -> "changed".asJson
    )
    for
      _ <- reset()
      _ <- taskStore.addTask(task)
      result <- ScheduleTool.call(input.asObject.get, mkCtx())
      rows <- taskStore.loadTasks("s1")
    yield
      assert(result.isLeft)
      assertEquals(rows.head.due, task.due)
      assertEquals(rows.head.content, task.content)

  test("Schedule edit explicitly corrects the creation zone and preserves occurrence identity"):
    val at = java.time.Instant.parse("2035-01-01T09:00:00Z").toEpochMilli
    val moved = java.time.Instant.parse("2035-01-01T00:00:00Z").toEpochMilli
    val occurrence = TodoOccurrence.create("correct-zone", at, 0L)
    val task = ScheduledTask(
      id = "correct-zone",
      sessionId = "s1",
      content = "remind",
      triggerAt = at,
      createdAt = 1L,
      kind = Some(ScheduledTask.KindTodo),
      due = Some(TodoDue.Once(at, "Europe/London", "2035-01-01T09:00", None)),
      nextDueAt = Some(at),
      occurrences = List(occurrence)
    )
    val input = Json.obj("action" -> "edit".asJson, "id" -> task.id.asJson, "creationZone" -> "Asia/Tokyo".asJson)
    for
      _ <- reset()
      _ <- taskStore.addTask(task)
      result <- ScheduleTool.call(input.asObject.get, mkCtx())
      _ = assert(
        result.left.exists(_.message.contains("旧版定时任务已转为只读")),
        s"legacy Schedule edit must be read-only after Slice 3' cutover: $result"
      )
      _ <- taskStore.changeCreationZone(task.id, "Asia/Tokyo", System.currentTimeMillis())
      rows <- taskStore.loadTasks("s1")
    yield
      assertEquals(rows.head.occurrences.head.scheduledAt, moved)
      assertEquals(rows.head.occurrences.head.key, occurrence.key)

  test("② [端到端] 工具面 kind=todo 无选项 ⇒ 拒绝（纯面向人管理）且零落库"):
    (for
      _ <- reset()
      res <- IO(callTool(Json.obj("kind" -> "todo".asJson, "content" -> "确认发布窗口".asJson)))
      stored <- taskStore.getAllTodos
      events <- eventTaskStore.listAll()
    yield
      assert(res.isLeft, s"无选项的待办创建必须被拒，实得 $res")
      assert(
        res.left.toOption.get.message.contains("纯面向人管理"),
        s"拒绝串必须声明纯面向人管理契约（EventTask 迁移后选项闸归 WS 写侧），实得：${res.left.toOption.get.message}"
      )
      assertEquals(stored, Nil, "被拒的创建不得落库")
      assertEquals(events, Nil, "被拒的创建不得落任何库")
    )

  test("② [端到端] 工具面 kind=todo 带选项 ⇒ 同样拒绝（写入口已闭，仅界面可增改）"):
    val decision = Json.obj(
      "question" -> "是否合并 release 分支？".asJson,
      "options" -> Json.arr(
        Json.obj("id" -> "o1".asJson, "title" -> "批准合并".asJson),
        Json.obj(
          "id" -> "o2".asJson,
          "title" -> "看截图再定".asJson,
          "media" -> Json.arr(
            Json.obj(
              "kind" -> "image".asJson,
              "refType" -> "attachment".asJson,
              "ref" -> "att-1".asJson,
              "role" -> "cover".asJson
            ),
            Json.obj("kind" -> "image".asJson, "refType" -> "attachment".asJson, "ref" -> "att-2".asJson)
          )
        )
      )
    )
    (for
        _ <- reset()
        res <- IO(callTool(Json.obj("kind" -> "todo".asJson, "content" -> "等 CI 绿后合并".asJson, "decision" -> decision)))
        stored <- taskStore.getAllTodos
      yield
        assert(res.isLeft, s"带选项也不放行——工具面无待办写入口，实得 $res")
        assert(res.left.toOption.get.message.contains("纯面向人管理"))
        assertEquals(stored, Nil, "带选项的拒绝同样零落库")
        // 选项/媒体的归一化闸仍由 ③④ 节单元测钉住（WS 写侧在用）。
    )

  test("② [端到端] 工具面 kind=task 不受选项强制（EventTask 迁移后落 event-tasks）"):
    val future = System.currentTimeMillis() + 3_600_000L
    (for
      _ <- reset()
      res <- IO(callTool(Json.obj("kind" -> "task".asJson, "content" -> "例行汇报".asJson, "triggerAt" -> future.asJson)))
      stored <- taskStore.getAllPendingTasks
      events <- eventTaskStore.listAll()
    yield
      assert(res.isRight, s"定时任务面不需要选项，实得 $res")
      assertEquals(stored, Nil, "定时任务不再写 legacy 存储（EventTask 迁移）")
      assertEquals(events.count(_.kind == EventTaskKind.Scheduled), 1)
      assertEquals(events.head.source, EventTaskSource.AgentTool)
      assertEquals(events.head.targetSessionId, "s-taxonomy")
    )

  test("② [端到端] decision 形态错 ⇒ 工具面恒拒（malformed 闸现归 WS 写侧）"):
    (for
      _ <- reset()
      res <- IO(
        callTool(
          Json.obj(
            "kind" -> "todo".asJson,
            "content" -> "x".asJson,
            "decision" -> Json.obj("options" -> Json.arr(Json.fromString("裸字符串选项")))
          )
        )
      )
      stored <- taskStore.getAllTodos
    yield
      // decodeDecision 的 TODO_DECISION_MALFORMED 闸单元覆盖在本 spec ③ 节，
      // WS 写侧的拒绝面（crDecisionViolation）钉在 TodoUnifyFramesSpec；工具面
      // 在到达 decision 解析之前就已按纯面向人管理契约拒绝。
      assert(res.isLeft)
      assert(res.left.toOption.get.message.contains("纯面向人管理"))
      assertEquals(stored, Nil)
    )

end TodoTaxonomySpec

object TodoTaxonomySpec:

  /** 其它 spec 造「合法待办创建参数」时复用的最小 decision（选项 ≥1、title 非空）。 */
  val sampleDecision: Json =
    Json.obj(
      "question" -> "是否照此办理？".asJson,
      "options" -> Json.arr(
        Json.obj("id" -> "o1".asJson, "title" -> "是".asJson),
        Json.obj("id" -> "o2".asJson, "title" -> "否，先讨论".asJson)
      )
    )
