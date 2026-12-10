package nebflow.core.tools

import cats.effect.IO
import cats.syntax.parallel.*
import fs2.Stream
import io.circe.JsonObject
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.actor.{ActorSystem, AgentCommand, Behaviors}
import nebflow.agent.{AgentCore, SharedResources, SpecResources}
import nebflow.core.delegate.{DualModeConfig, KernelChildSpawnGate}
import nebflow.core.entity.BuiltinAgents
import nebflow.shared.{LlmHandle, LlmRequest, LlmResponse, PathUtil, StreamChunk, ToolCall}

import java.nio.file.{Files, Path}
import java.util.concurrent.atomic.AtomicInteger
import scala.collection.concurrent.TrieMap
import scala.concurrent.duration.*

class SubagentWritableSpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 120.seconds

  private val originalRoot = PathUtil.dataRoot
  private val tempRoot: Path = Files.createTempDirectory("subagent-writable-spec-data-")

  override def beforeAll(): Unit =
    Files.createDirectories(tempRoot.resolve("agents"))
    Files.writeString(tempRoot.resolve(nebflow.shared.Branding.configFileName), "{}")
    PathUtil.setDataRoot(os.Path(tempRoot))

  override def afterAll(): Unit =
    PathUtil.setDataRoot(originalRoot)
    try deleteRecursively(tempRoot)
    catch case _: Throwable => ()

  private def deleteRecursively(path: Path): Unit =
    if Files.exists(path) then
      if Files.isDirectory(path) then
        val ds = Files.newDirectoryStream(path)
        try ds.forEach(deleteRecursively)
        finally ds.close()
      Files.deleteIfExists(path)

  private def runGit(cwd: Path, args: String*): (Int, String) =
    import scala.jdk.CollectionConverters.*
    val pb = new ProcessBuilder(("git" +: args).asJava)
    pb.directory(cwd.toFile)
    pb.redirectErrorStream(true)
    val p = pb.start()
    val out = new String(p.getInputStream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
    val code = p.waitFor()
    (code, out)

  private def initTempGitRepo(): Path =
    val repo = Files.createTempDirectory("subagent-writable-git-")
    assertEquals(runGit(repo, "init")._1, 0)
    assertEquals(runGit(repo, "config", "user.email", "test@example.com")._1, 0)
    assertEquals(runGit(repo, "config", "user.name", "Test User")._1, 0)
    Files.writeString(repo.resolve("README.md"), "hello\n")
    assertEquals(runGit(repo, "add", "README.md")._1, 0)
    assertEquals(runGit(repo, "commit", "-m", "initial")._1, 0)
    repo

  private class ScriptedLlm(
    handler: LlmRequest => IO[List[StreamChunk]],
    captured: TrieMap[String, List[LlmRequest]] = TrieMap.empty
  ) extends LlmHandle[IO]:
    def send(req: LlmRequest): IO[LlmResponse] = IO.raiseError(new RuntimeException("send not expected"))

    def sendStream(
      req: LlmRequest,
      onAttempt: Option[nebflow.shared.FallbackAttempt => IO[Unit]] = None
    ): Stream[IO, StreamChunk] =
      Stream.eval(IO(captured.updateWith(req.sessionId)(prev => Some(prev.getOrElse(Nil) :+ req)))) >>
        Stream.evalSeq(handler(req))

  private def dummyParent(system: ActorSystem): IO[nebflow.actor.ActorRef[AgentCommand]] =
    def loop: nebflow.actor.Behavior[AgentCommand] =
      Behaviors.receiveMessage[AgentCommand](_ => IO.pure(loop))
    system.spawn(loop, s"parent-${scala.util.Random.nextInt(100000)}")

  private def withEnv[A](llm: LlmHandle[IO])(
    f: (ActorSystem, SharedResources, nebflow.actor.ActorRef[AgentCommand]) => IO[A]
  ): IO[A] =
    val system = ActorSystem("subagent-writable-spec")
    (for
      parent <- dummyParent(system)
      res <- SpecResources.mkResources(system, os.Path(tempRoot), llm)
      out <- f(system, res, parent)
    yield out).guarantee(system.stopAll.handleErrorWith(_ => IO.unit))

  test("1. default mode='readonly' preserves 6-tool face and returns plain text without hand-back envelope") {
    val captured = TrieMap.empty[String, List[LlmRequest]]
    val llm = new ScriptedLlm(
      _ => IO.pure(List(StreamChunk.TextDelta("recon ok"), StreamChunk.Done(None, None))),
      captured
    )
    withEnv(llm) { (system, res, parent) =>
      val ctx = ToolContext(
        projectRoot = tempRoot.toString,
        sessionId = Some("parent-ro"),
        rootSessionId = Some("parent-ro"),
        sharedResources = Some(res),
        actorSystem = Some(system),
        agentActorRef = Some(parent)
      )
      for
        out <- SubagentTool.call(JsonObject.fromIterable(List("prompt" -> "find files".asJson)), ctx)
        _ = assertEquals(out, Right("recon ok"))
        reqs = captured.values.flatten.toList
        _ = assert(reqs.nonEmpty)
        toolNames = reqs.head.tools.getOrElse(Nil).map(_.name).toSet
        _ = assert(AgentCore.SubagentFixedTools.subsetOf(toolNames))
        _ = assert(!toolNames.contains("Write"), "readonly must not expose Write")
        _ = assert(!toolNames.contains("Edit"), "readonly must not expose Edit")
      yield ()
    }
  }

  test(
    "2. mode='worker' exposes 8 tools, forbids recursion/orchestration, and enforces parentAllowedTools intersection"
  ) {
    val workerDef = BuiltinAgents.entry(BuiltinAgents.SubagentWorkerName).get.toAgentDef
    val fixed = AgentCore.fixedToolsFor(workerDef)
    assertEquals(fixed, AgentCore.SubagentWorkerFixedTools)
    assertEquals(fixed, Set("Read", "Write", "Edit", "Glob", "Grep", "Bash", "WebSearch", "WebFetch"))
    List(
      "Subagent",
      "AskUserQuestion",
      "AskHost",
      "Delegate",
      "Mail",
      "ChainWrite",
      "NodeEdit",
      "TaskBoard",
      "Pop",
      "Schedule",
      "MemoryNote"
    )
      .foreach(forbidden => assert(!fixed.contains(forbidden), s"worker must forbid $forbidden"))

    val captured = TrieMap.empty[String, List[LlmRequest]]
    val llm = new ScriptedLlm(
      _ => IO.pure(List(StreamChunk.TextDelta("worker done"), StreamChunk.Done(None, None))),
      captured
    )
    withEnv(llm) { (system, res, parent) =>
      val ctx = ToolContext(
        projectRoot = tempRoot.toString,
        sessionId = Some("parent-tight"),
        rootSessionId = Some("parent-tight"),
        sharedResources = Some(res),
        actorSystem = Some(system),
        agentActorRef = Some(parent),
        parentAllowedTools = Some(Set("Read", "Edit", "Bash"))
      )
      for
        badMode <- SubagentTool.call(
          JsonObject.fromIterable(List("prompt" -> "x".asJson, "mode" -> "admin".asJson)),
          ctx
        )
        _ = assert(badMode.isLeft)
        badIso <- SubagentTool.call(
          JsonObject.fromIterable(List("prompt" -> "x".asJson, "isolation" -> "docker".asJson)),
          ctx
        )
        _ = assert(badIso.isLeft)
        out <- SubagentTool.call(
          JsonObject.fromIterable(List("prompt" -> "edit x".asJson, "mode" -> "worker".asJson)),
          ctx
        )
        _ = assert(out.isRight, s"worker failed: $out")
        body = out.toOption.get
        _ = assert(body.contains("[Subagent hand-back]"))
        _ = assert(body.contains("mode: worker"))
        _ = assert(body.contains("isolation: workspace"))
        _ = assert(body.contains("worker done"))
        reqs = captured.values.flatten.toList
        _ = assert(reqs.nonEmpty)
        toolNames = reqs.head.tools.getOrElse(Nil).map(_.name).toSet
        _ = assertEquals(
          toolNames,
          Set("Read", "Edit", "Bash"),
          "one-way tightening must intersect with parentAllowedTools"
        )
      yield ()
    }
  }

  test("3. Nebula root session keeps Subagent closed (RootOrchestrationTools unchanged)") {
    assert(!AgentCore.RootOrchestrationTools.contains("Subagent"))
    assertEquals(AgentCore.RootOrchestrationTools.size, AgentCore.RootOrchestrationToolsExpectedSize)
    val nebulaDef = BuiltinAgents.entry("Nebula").get.toAgentDef
    assert(!AgentCore.fixedToolsFor(nebulaDef).contains("Subagent"))
  }

  test("4. KernelChildSpawnGate exempts subagent-worker while still refusing non-leaf spawns") {
    val sid = "delegate-nebflow-k7w12345"
    val allowWorker = KernelChildSpawnGate.judge(
      Some(sid),
      _ => Some(DualModeConfig.ModeKernel),
      "subagent-w1",
      BuiltinAgents.SubagentWorkerName
    )
    assertEquals(allowWorker, Right(()))

    val denyExecutor = KernelChildSpawnGate.judge(
      Some(sid),
      _ => Some(DualModeConfig.ModeKernel),
      "node-1",
      BuiltinAgents.ExecutorName
    )
    assert(denyExecutor.isLeft)
    assert(denyExecutor.left.toOption.get.contains("R-3a"))
  }

  test("5. isolation='workspace' serializes concurrent workers on the same workspace and injects ResetHazardLine") {
    val activeCount = new AtomicInteger(0)
    val maxConcurrent = new AtomicInteger(0)
    val captured = TrieMap.empty[String, List[LlmRequest]]

    val llm = new ScriptedLlm(
      _ =>
        for
          now <- IO(activeCount.incrementAndGet())
          _ <- IO(maxConcurrent.updateAndGet(prev => math.max(prev, now)))
          _ <- IO.sleep(150.millis)
          _ <- IO(activeCount.decrementAndGet())
        yield List(StreamChunk.TextDelta("serialized ok"), StreamChunk.Done(None, None)),
      captured
    )

    withEnv(llm) { (system, res, parent) =>
      val wsDir = Files.createTempDirectory("subagent-ws-lock-")
      val ctx = ToolContext(
        projectRoot = wsDir.toString,
        sessionId = Some("parent-ws"),
        rootSessionId = Some("parent-ws"),
        sharedResources = Some(res),
        actorSystem = Some(system),
        agentActorRef = Some(parent)
      )
      val callInput = JsonObject.fromIterable(
        List("prompt" -> "do work".asJson, "mode" -> "worker".asJson, "isolation" -> "workspace".asJson)
      )
      (for
        results <- List(
          SubagentTool.call(callInput, ctx),
          SubagentTool.call(callInput, ctx)
        ).parSequence
        _ = assert(results.forall(_.isRight), s"results: $results")
        _ = assertEquals(maxConcurrent.get(), 1, "per-workspace mutex must serialize concurrent workspace workers")
        allUserTexts = captured.values.flatten.flatMap(_.messages).map(_.content.left.getOrElse("")).mkString("\n")
        _ = assert(allUserTexts.contains("Never run reset-family commands"), "ResetHazardLine must be injected")
      yield ()).guarantee(IO {
        try deleteRecursively(wsDir)
        catch case _: Throwable => ()
      })
    }
  }

  test("6a. isolation='worktree' auto-cleans when no changes are made") {
    val repo = initTempGitRepo()
    val llm =
      new ScriptedLlm(_ => IO.pure(List(StreamChunk.TextDelta("nothing changed"), StreamChunk.Done(None, None))))
    withEnv(llm) { (system, res, parent) =>
      val ctx = ToolContext(
        projectRoot = repo.toString,
        sessionId = Some("parent-wt-clean"),
        rootSessionId = Some("parent-wt-clean"),
        sharedResources = Some(res),
        actorSystem = Some(system),
        agentActorRef = Some(parent)
      )
      for
        out <- SubagentTool.call(
          JsonObject.fromIterable(
            List("prompt" -> "inspect".asJson, "mode" -> "worker".asJson, "isolation" -> "worktree".asJson)
          ),
          ctx
        )
        _ = assert(out.isRight, s"worktree clean failed: $out")
        body = out.toOption.get
        _ = assert(body.contains("isolation: worktree"))
        _ = assert(body.contains("worktree: cleaned (no changes)"))
        (_, wtList) = runGit(repo, "worktree", "list")
        _ = assert(!wtList.contains("subagent/subagent-"), s"empty worktree must be cleaned up: $wtList")
      yield ()
    }.guarantee(IO {
      try deleteRecursively(repo)
      catch case _: Throwable => ()
    })
  }

  test("6b. isolation='worktree' retains worktree/branch and reports status/diff when changes are made") {
    val repo = initTempGitRepo()
    val turn = new AtomicInteger(0)
    val llm = new ScriptedLlm({ _ =>
      val n = turn.incrementAndGet()
      if n == 1 then
        IO.pure(
          List(
            StreamChunk.ToolCallChunk(
              ToolCall(
                "tc-bash-1",
                "Bash",
                JsonObject.fromIterable(List("command" -> "echo hello worktree > worker-output.txt".asJson))
              )
            ),
            StreamChunk.Done(None, None)
          )
        )
      else IO.pure(List(StreamChunk.TextDelta("wrote worker-output.txt"), StreamChunk.Done(None, None)))
    })

    withEnv(llm) { (system, res, parent) =>
      val ctx = ToolContext(
        projectRoot = repo.toString,
        sessionId = Some("parent-wt-dirty"),
        rootSessionId = Some("parent-wt-dirty"),
        sharedResources = Some(res),
        actorSystem = Some(system),
        agentActorRef = Some(parent)
      )
      for
        out <- SubagentTool.call(
          JsonObject.fromIterable(
            List(
              "prompt" -> "create worker-output.txt".asJson,
              "mode" -> "worker".asJson,
              "isolation" -> "worktree".asJson
            )
          ),
          ctx
        )
        _ = assert(out.isRight, s"worktree dirty failed: $out")
        body = out.toOption.get
        _ = assert(body.contains("[Subagent hand-back]"))
        _ = assert(body.contains("isolation: worktree"))
        _ = assert(body.contains("worktree: "))
        _ = assert(body.contains("branch: subagent/subagent-"))
        _ = assert(body.contains("git status --short:"))
        _ = assert(body.contains("worker-output.txt"))
        _ = assert(!Files.exists(repo.resolve("worker-output.txt")), "main checkout must remain untouched")
      yield ()
    }.guarantee(IO {
      try deleteRecursively(repo)
      catch case _: Throwable => ()
    })
  }

  test("7. maxTurns strips tools on final turn and forces text summary") {
    val captured = TrieMap.empty[String, List[LlmRequest]]
    val prevProp = System.getProperty("nebflow.subagent.workerMaxTurns")
    val turn = new AtomicInteger(0)
    val llm = new ScriptedLlm(
      { _ =>
        val n = turn.incrementAndGet()
        if n == 1 then
          IO.pure(
            List(
              StreamChunk.ToolCallChunk(
                ToolCall("tc-1", "Glob", JsonObject.fromIterable(List("pattern" -> "*.md".asJson)))
              ),
              StreamChunk.Done(None, None)
            )
          )
        else IO.pure(List(StreamChunk.TextDelta("forced summary at maxTurns"), StreamChunk.Done(None, None)))
      },
      captured
    )

    (IO(System.setProperty("nebflow.subagent.workerMaxTurns", "2")) *>
      withEnv(llm) { (system, res, parent) =>
        val ctx = ToolContext(
          projectRoot = tempRoot.toString,
          sessionId = Some("parent-maxturns"),
          rootSessionId = Some("parent-maxturns"),
          sharedResources = Some(res),
          actorSystem = Some(system),
          agentActorRef = Some(parent)
        )
        for
          out <- SubagentTool.call(
            JsonObject.fromIterable(List("prompt" -> "loop".asJson, "mode" -> "worker".asJson)),
            ctx
          )
          _ = assert(out.isRight, s"maxTurns run failed: $out")
          _ = assert(out.toOption.get.contains("forced summary at maxTurns"))
          reqs = captured.values.flatten.toList
          _ = assertEquals(reqs.size, 2)
          _ = assert(reqs.head.tools.getOrElse(Nil).nonEmpty, "turn 1 should have tools")
          _ = assertEquals(reqs(1).tools, Some(Nil), "turn 2 (>= maxTurns=2) must strip all tools")
        yield ()
      }).guarantee(IO {
      if prevProp == null then System.clearProperty("nebflow.subagent.workerMaxTurns")
      else System.setProperty("nebflow.subagent.workerMaxTurns", prevProp)
    })
  }
end SubagentWritableSpec
