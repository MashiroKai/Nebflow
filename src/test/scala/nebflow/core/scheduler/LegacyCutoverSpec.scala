package nebflow.core.scheduler

import cats.effect.IO
import cats.effect.kernel.Ref
import io.circe.Json
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.agent.SharedResources
import nebflow.core.eventtask.{EventTask, EventTaskKind, EventTaskSource, EventTaskStore, EventTriggerSpec}
import nebflow.core.todo.HumanTodoStore
import nebflow.core.tools.{ScheduleTool, ToolContext}

import scala.collection.mutable.ListBuffer

/**
 * Slice 3'（自动任务收尾批 2026-12-04）：切流与显式认领的行为面验证。
 *
 * 覆盖两条语义红线：
 *   ① Ask→待办镜像在注入 HumanTodoStore 时必须随行镜像（attach/retire 双向），
 *      未注入（None）时保持旧口径零变化 ⇒ 既有 3 参构造点不受影响；
 *   ② 旧版 ScheduledTask 行转为只读：agent 工具面的 edit 不得静默改旧行，
 *      必须提示用户到面板显式「迁入」，而 EventTask 行照旧可编辑。
 */
class LegacyCutoverSpec extends CatsEffectSuite:

  private val tempRoot: os.Path = os.pwd / "target" / "test-legacy-cutover"

  private def resetRoot(scope: String): IO[os.Path] = IO.blocking {
    val root = tempRoot / scope
    if os.exists(root) then os.remove.all(root)
    os.makeDir.all(root)
    root
  }

  /** 同仓内既有先例（AgentActivityWritePathSpec.mkResources）：未触及的协作者留 null。 */
  private def mkResources(
    root: os.Path,
    schedStore: ScheduledTaskStore,
    eventStore: EventTaskStore
  ): SharedResources =
    SharedResources(
      llm = null,
      dispatcher = null,
      sessionStore = null,
      projectRoot = root,
      thinkingConfigRef = Ref.unsafe[IO, nebflow.shared.ThinkingConfig](nebflow.shared.ThinkingConfig()),
      rateLimiter = null,
      fileChangeTracker = null,
      contextWindow = 0,
      agentLibrary = null,
      taskStore = null,
      historyArchiver = null,
      fileLockManager = null,
      sessionModelOverrides = Ref.unsafe[IO, Map[String, nebflow.llm.ModelCandidate]](Map.empty),
      providerRegistry = null,
      healthMonitor = null.asInstanceOf[nebflow.llm.ProviderHealthMonitor],
      actorSystem = null,
      voiceMutedRef = Ref.unsafe[IO, Boolean](false),
      scheduledTaskStore = schedStore,
      eventTaskStore = eventStore,
      humanTodoStore = new HumanTodoStore(root / "human-todos")
    )

  test("AskTodoBridge mirrors attach and retire into HumanTodoStore when the store is wired"):
    val frames = ListBuffer.empty[Json]
    for
      root <- resetRoot("bridge")
      schedStore = new ScheduledTaskStore(root / "scheduled-tasks")
      humanStore = new HumanTodoStore(root / "human-todos")
      bridge = new AskTodoBridge(schedStore, None, j => IO.delay { frames += j }.void, Some(humanStore))
      _ <- bridge.attach("s1", "req-1", "是否继续部署？", "coder", Some("stand"))
      afterAttach <- humanStore.listAll()
      _ <- bridge.retire("req-1")
      afterRetire <- humanStore.listAll()
    yield
      assert(afterAttach.exists(_.id == AskTodoBridge.nameOf("req-1")), s"mirror row missing: ${afterAttach.map(_.id)}")
      assert(!afterRetire.exists(_.id == AskTodoBridge.nameOf("req-1")), "retire must clear the mirror row")
      assert(
        frames.exists(_.hcursor.get[String]("type").toOption.contains("humanTodoCreated")),
        "attach must broadcast humanTodoCreated"
      )
      assert(
        frames.exists(_.hcursor.get[String]("type").toOption.contains("humanTodoDeleted")),
        "retire must broadcast humanTodoDeleted"
      )

  test("AskTodoBridge without a HumanTodoStore keeps the legacy single-store behaviour"):
    val frames = ListBuffer.empty[Json]
    for
      root <- resetRoot("bridge-none")
      schedStore = new ScheduledTaskStore(root / "scheduled-tasks")
      humanStore = new HumanTodoStore(root / "human-todos")
      bridge = new AskTodoBridge(schedStore, None, j => IO.delay { frames += j }.void)
      _ <- bridge.attach("s1", "req-2", "是否继续部署？", "coder")
      mirrored <- humanStore.listAll()
      pending <- schedStore.getAllTodos
    yield
      assertEquals(mirrored.length, 0, "unwired bridge must not touch HumanTodoStore")
      assert(pending.exists(_.name.contains(AskTodoBridge.nameOf("req-2"))), "legacy path still writes the old store")

  test("agent-facing edit rejects an un-claimed legacy row and still edits an EventTask"):
    for
      root <- resetRoot("edit-routing")
      schedStore = new ScheduledTaskStore(root / "scheduled-tasks")
      eventStore = new EventTaskStore(root / "event-tasks")
      now = 1_764_672_000_000L
      legacy = ScheduledTask.create("s1", "旧任务", now + 60_000L, name = Some("旧任务"))
      _ <- schedStore.addTask(legacy)
      ev = EventTask.create(
        title = "新任务",
        content = "新任务内容",
        targetSessionId = "s1",
        kind = EventTaskKind.Scheduled,
        triggerSpec = EventTriggerSpec.Scheduled(now + 60_000L, None),
        source = EventTaskSource.System,
        now = now
      )
      _ <- eventStore.create(ev)
      ctx = ToolContext(
        projectRoot = root.toString,
        sessionId = Some("s1"),
        sharedResources = Some(mkResources(root, schedStore, eventStore))
      )
      legacyEdit <- ScheduleTool.call(
        io.circe.JsonObject("action" -> "edit".asJson, "id" -> legacy.id.asJson, "content" -> "改写".asJson),
        ctx
      )
      evEdit <- ScheduleTool.call(
        io.circe.JsonObject("action" -> "edit".asJson, "id" -> ev.id.asJson, "content" -> "已更新内容".asJson),
        ctx
      )
      legacyAfter <- schedStore.findTaskById(legacy.id)
    yield
      assert(legacyEdit.isLeft, s"legacy edit must be refused, got $legacyEdit")
      assert(
        legacyEdit.swap.toOption.exists(_.message.contains("迁入")),
        s"refusal must point at the 迁入 action, got ${legacyEdit.swap.toOption.map(_.message)}"
      )
      assertEquals(legacyAfter.map(_.content), Some("旧任务"), "legacy row must stay untouched")
      assert(evEdit.isRight, s"event task edit must succeed, got $evEdit")
