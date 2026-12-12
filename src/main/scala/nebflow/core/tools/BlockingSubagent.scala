package nebflow.core.tools

import cats.effect.IO
import cats.effect.kernel.Deferred
import cats.effect.std.Semaphore
import io.circe.JsonObject
import io.circe.syntax.*
import nebflow.actor.*
import nebflow.agent.*
import nebflow.core.AgentRuntimePort
import nebflow.core.delegate.DelegateRegistry
import nebflow.core.node.NodeRunner
import nebflow.shared.{Defaults, NebflowLogger, SubAgentTask}

import java.nio.file.{Files, Path, Paths}
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

enum SubagentMode(val wireName: String):
  case Readonly extends SubagentMode("readonly")
  case Worker extends SubagentMode("worker")

enum SubagentIsolation(val wireName: String):
  case Workspace extends SubagentIsolation("workspace")
  case Worktree extends SubagentIsolation("worktree")

/**
 * BlockingSubagent — single spawn point for blocking subagent sessions
 * (`subagent` recon and `subagent-worker` synchronous writable worker).
 *
 * ==完成桥（wsSend 间谍）==
 * 子会话的流事件本来就要经 `wsSend` 上行（面板渲染面）——本点在路由包装外再包
 * 一层间谍：见到 `agentDone` / `agentEnd` 且归属本子会话（nodeSessionId 或
 * agentId 命中）即完成 Deferred。零新协议、零新 actor；超时（[[Timeout]]）
 * 是兜底而非主路径。
 *
 * ==活性判定窗（120s）+ 硬顶（15min）==
 * spawn 后预算窗（[[Defaults.SubagentStartBudgetMs]]，默认 120s）内子会话
 * **零事件帧** = 判子死（`subagent-never-started`）。
 *
 * ==并发与隔离治理（P1 + P2）==
 * - `mode="readonly"`：无写锁，全并发。
 * - `mode="worker", isolation="workspace"`：按规范化工作区路径持有 `Semaphore[IO](1)`
 *   写互斥锁，将同轮 `parTraverse` 并发写入串行化，并注入 `ResetHazardLine`。
 * - `mode="worker", isolation="worktree"`：自动创建 `.stand/worktrees/subagent-<id>`
 *   独立分支实现真并行；结束后无改动自动清理，有改动保留并在 `[Subagent hand-back]`
 *   信封返回路径、分支、`git status --short` 与 `git diff --stat`。
 */
object BlockingSubagent:
  private val logger = NebflowLogger(getClass)

  export SubagentPrimitives.{Timeout, NeverStartedToken, startBudget, awaitResult, reap, startSpy, spy}

  private val workspaceLocks = new ConcurrentHashMap[String, Semaphore[IO]]()

  private[tools] def normalizeWorkspaceKey(path: String): String =
    val p = Paths.get(path)
    val resolved =
      try p.toRealPath()
      catch case _: Throwable => p.toAbsolutePath.normalize()
    val str = resolved.toString
    if System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win") then str.toLowerCase(Locale.ROOT)
    else str

  private[tools] def workspaceLockFor(path: String): Semaphore[IO] =
    val key = normalizeWorkspaceKey(path)
    workspaceLocks.computeIfAbsent(
      key,
      _ => Semaphore[IO](1).unsafeRunSync()(using cats.effect.unsafe.implicits.global)
    )

  final case class WorktreeResult(
    path: String,
    branch: String,
    cleaned: Boolean
  )

  /** 阻塞运行一次子会话。返回子会话最终文本（向后兼容接口，默认只读侦察）。 */
  def run(
    prompt: String,
    description: String,
    ctx: ToolContext,
    defName: String = nebflow.core.entity.BuiltinAgents.SubagentName
  ): IO[Either[ToolError, String]] =
    val mode =
      if defName == nebflow.core.entity.BuiltinAgents.SubagentWorkerName then SubagentMode.Worker
      else SubagentMode.Readonly
    runInternal(prompt, description, ctx, defName, mode, SubagentIsolation.Workspace)

  /** 带模式与隔离策略的阻塞子会话入口（SubagentTool 消费）。 */
  def runWithOptions(
    prompt: String,
    description: String,
    ctx: ToolContext,
    mode: SubagentMode = SubagentMode.Readonly,
    isolation: SubagentIsolation = SubagentIsolation.Workspace
  ): IO[Either[ToolError, String]] =
    val defName = mode match
      case SubagentMode.Readonly => nebflow.core.entity.BuiltinAgents.SubagentName
      case SubagentMode.Worker => nebflow.core.entity.BuiltinAgents.SubagentWorkerName
    val effectiveIsolation = mode match
      case SubagentMode.Readonly => SubagentIsolation.Workspace
      case SubagentMode.Worker => isolation
    runInternal(prompt, description, ctx, defName, mode, effectiveIsolation)

  private def runInternal(
    prompt: String,
    description: String,
    ctx: ToolContext,
    defName: String,
    mode: SubagentMode,
    isolation: SubagentIsolation
  ): IO[Either[ToolError, String]] =
    (ctx.actorSystem, ctx.sharedResources) match
      case (Some(system), Some(resources)) =>
        if ctx.depth >= DelegateTool.MaxDepth then
          IO.pure(Left(ToolError(s"Maximum sub-agent depth (${DelegateTool.MaxDepth}) reached.")))
        else
          val workspacePath = ctx.sessionCwd.getOrElse(ctx.projectRoot)
          val runBody = executeSpawned(system, resources, prompt, description, ctx, defName, mode, isolation)
          if mode == SubagentMode.Worker && isolation == SubagentIsolation.Workspace then
            workspaceLockFor(workspacePath).permit.use(_ => runBody)
          else runBody
      case _ =>
        IO.pure(Left(ToolError("Subagent requires ActorSystem and SharedResources")))

  private def executeSpawned(
    system: ActorSystem,
    resources: AgentRuntimePort,
    prompt: String,
    description: String,
    ctx: ToolContext,
    defName: String,
    mode: SubagentMode,
    isolation: SubagentIsolation
  ): IO[Either[ToolError, String]] =
    val childId = s"subagent-${java.util.UUID.randomUUID().toString.take(8)}"
    val parentSid = ctx.sessionId
    val childDepth = ctx.depth + 1
    val startMs = System.currentTimeMillis()

    def spawnAndAwait(
      effectiveProjectRoot: String,
      effectiveCwd: String,
      worktreeSetup: Option[(String, String)] // (branchName, baseSha)
    ): IO[Either[ToolError, String]] =
      for
        resolvedPrompt <- resources.msgTokens.resolveForAgent(prompt)
        done <- IO.deferred[Option[String]]
        started <- IO.deferred[Unit]
        childWsSend = SubagentPrimitives.startSpy(
          started,
          SubagentPrimitives.spy(done, childId, DelegateTool.routeWsSendFor(childId, parentSid, ctx.wsSend))
        )
        baseDef = nebflow.core.entity.BuiltinAgents.entry(defName).map(_.toAgentDef).get
        agentDef =
          if mode == SubagentMode.Worker then
            baseDef.copy(
              parentAllowedTools = ctx.parentAllowedTools,
              maxTurns = Some(Defaults.SubagentWorkerMaxTurns)
            )
          else baseDef.copy(parentAllowedTools = ctx.parentAllowedTools)
        params = NodeRunner.SpawnParams(
          agentDef = agentDef,
          resources = resources,
          sessionId = childId,
          sessionName = description,
          depth = childDepth,
          parentRef = ctx.agentActorRef,
          wsSend = childWsSend,
          projectRoot = Some(effectiveProjectRoot),
          sessionCwd = Some(effectiveCwd),
          sessionDevice = ctx.defaultDevice,
          projectBinding = ctx.projectBinding,
          rootSessionId = rootOf(ctx)
        )
        ref <- NodeRunner.spawnAgentActor(system, params)
        regNow <- resources.agentRegistry.get
        ownerBotIdOpt <- BotIdentityResolver.resolveBotIdForHierarchy(
          sessionId = childId,
          parentSessionId = parentSid.getOrElse(""),
          rootSessionId = rootOf(ctx),
          registry = regNow,
          sessionStore = resources.sessionStore
        )
        _ <- NodeRunner.registerAgent(
          resources,
          id = childId,
          ref = ref,
          kind = nebflow.actor.AgentKind.Delegate,
          rootSessionId = rootOf(ctx),
          parentRef = ctx.agentActorRef,
          startedAt = System.currentTimeMillis(),
          lastActivityMs = System.currentTimeMillis(),
          parentSessionId = parentSid.getOrElse(""),
          ownerBotId = ownerBotIdOpt
        )
        _ <- resources.subAgentTaskStore
          .recordTask(
            SubAgentTask(
              taskId = childId,
              parentSessionId = parentSid.getOrElse(""),
              agentName = defName,
              prompt = resolvedPrompt,
              description = description,
              status = "running",
              retryCount = 0,
              spawnedAt = System.currentTimeMillis(),
              completedAt = None,
              lastError = None,
              source = "subagent",
              toolCallId = Option(ctx.toolCallId).filter(_.nonEmpty)
            )
          )
          .handleErrorWith(e => logger.warn(s"subAgentTaskStore.recordTask failed: ${e.getMessage}"))
        includeResetHazard = mode == SubagentMode.Worker && isolation == SubagentIsolation.Workspace
        firstMessage =
          if includeResetHazard then promptWithWorkerRule(resolvedPrompt)
          else promptWithRule(resolvedPrompt)
        _ <- ref ! AgentCommand.UserInput(firstMessage, None)
        result <- SubagentPrimitives.awaitResult(
          started = started,
          done = done,
          childId = childId,
          stopChild = (reason: String) => (ref ! AgentCommand.Stop(reason)).attempt.void,
          emitPanelDone = childWsSend(
            io.circe.Json.obj("type" -> "agentDone".asJson, "agentId" -> childId.asJson)
          ).attempt.void
        )
        _ <- SubagentPrimitives.reap(
          resources = resources,
          parentSessionId = parentSid.getOrElse(""),
          childId = childId,
          childRef = ref,
          completed = result.isRight
        )
        durationMs = System.currentTimeMillis() - startMs
        finalResult <- worktreeSetup match
          case Some((branchName, baseSha)) =>
            finalizeWorktree(
              repoRoot = ctx.projectRoot,
              worktreePath = effectiveCwd,
              branchName = branchName,
              baseSha = baseSha,
              durationMs = durationMs,
              result = result
            )
          case None =>
            if mode == SubagentMode.Worker then
              result match
                case Right(text) =>
                  collectGitSummary(effectiveCwd, baseSha = None).map { case (statusShort, diffStat, _) =>
                    Right(formatHandBack(mode, isolation, durationMs, None, statusShort, diffStat, text))
                  }
                case left => IO.pure(left)
            else IO.pure(result)
      yield finalResult

    if mode == SubagentMode.Worker && isolation == SubagentIsolation.Worktree then
      prepareWorktree(ctx.projectRoot, childId).flatMap {
        case Left(err) => IO.pure(Left(err))
        case Right((worktreePath, branchName, baseSha)) =>
          spawnAndAwait(worktreePath, worktreePath, Some((branchName, baseSha)))
      }
    else
      val cwd = ctx.sessionCwd.getOrElse(ctx.projectRoot)
      spawnAndAwait(ctx.projectRoot, cwd, None)

  private def prepareWorktree(
    repoRoot: String,
    childId: String
  ): IO[Either[ToolError, (String, String, String)]] = IO.blocking {
    val rootPath = Paths.get(repoRoot)
    val gitCheck = runGit(rootPath, "rev-parse", "--git-dir")
    if gitCheck._1 != 0 then Left(ToolError("Subagent isolation='worktree' requires a git repository."))
    else
      val shaRes = runGit(rootPath, "rev-parse", "HEAD")
      if shaRes._1 != 0 then Left(ToolError(s"Failed to resolve HEAD for worktree: ${shaRes._2.trim}"))
      else
        val baseSha = shaRes._2.trim
        val worktreePath = rootPath.resolve(".stand").resolve("worktrees").resolve(childId).toAbsolutePath.normalize
        val branchName = s"subagent/$childId"
        Files.createDirectories(worktreePath.getParent)
        val addRes = runGit(rootPath, "worktree", "add", "-b", branchName, worktreePath.toString)
        if addRes._1 != 0 then Left(ToolError(s"Failed to create subagent worktree '$worktreePath': ${addRes._2.trim}"))
        else Right((worktreePath.toString, branchName, baseSha))
  }

  private def finalizeWorktree(
    repoRoot: String,
    worktreePath: String,
    branchName: String,
    baseSha: String,
    durationMs: Long,
    result: Either[ToolError, String]
  ): IO[Either[ToolError, String]] =
    for
      summary <- collectGitSummary(worktreePath, Some(baseSha))
      (statusShort, diffStat, newCommits) = summary
      hasChanges = statusShort.trim.nonEmpty || newCommits > 0
      cleaned <-
        if !hasChanges then cleanupWorktree(repoRoot, worktreePath, branchName).as(true)
        else IO.pure(false)
    yield result.map { text =>
      val wtInfo = WorktreeResult(path = worktreePath, branch = branchName, cleaned = cleaned)
      formatHandBack(
        SubagentMode.Worker,
        SubagentIsolation.Worktree,
        durationMs,
        Some(wtInfo),
        statusShort,
        diffStat,
        text
      )
    }

  private def cleanupWorktree(repoRoot: String, worktreePath: String, branchName: String): IO[Unit] =
    IO.blocking {
      val rootPath = Paths.get(repoRoot)
      val rmRes = runGit(rootPath, "worktree", "remove", "--force", worktreePath)
      val brRes = runGit(rootPath, "branch", "-D", branchName)
      (rmRes, brRes)
    }.flatMap { case ((rmCode, rmOut), (brCode, brOut)) =>
      val logRm =
        if rmCode != 0 then logger.warn(s"Failed to remove empty subagent worktree $worktreePath: ${rmOut.trim}")
        else IO.unit
      val logBr =
        if brCode != 0 then logger.warn(s"Failed to delete empty subagent branch $branchName: ${brOut.trim}")
        else IO.unit
      logRm *> logBr
    }.handleErrorWith(e => logger.warn(s"Worktree cleanup error for $worktreePath: ${e.getMessage}"))

  private def collectGitSummary(dir: String, baseSha: Option[String]): IO[(String, String, Int)] =
    IO.blocking {
      val p = Paths.get(dir)
      if !Files.exists(p) then ("", "", 0)
      else
        val check = runGit(p, "rev-parse", "--git-dir")
        if check._1 != 0 then ("", "", 0)
        else
          val statusRes = runGit(p, "status", "--short")
          val statusShort = if statusRes._1 == 0 then statusRes._2.trim else ""
          val newCommits = baseSha match
            case Some(sha) =>
              val cntRes = runGit(p, "rev-list", "--count", s"$sha..HEAD")
              if cntRes._1 == 0 then cntRes._2.trim.toIntOption.getOrElse(0) else 0
            case None => 0
          val diffStat = baseSha match
            case Some(sha) if newCommits > 0 =>
              val d1 = runGit(p, "diff", "--stat", s"$sha..HEAD")
              val d2 = runGit(p, "diff", "--stat")
              List(d1._2.trim, d2._2.trim).filter(_.nonEmpty).mkString("\n")
            case _ =>
              val d = runGit(p, "diff", "--stat")
              if d._1 == 0 then d._2.trim else ""
          (statusShort, diffStat, newCommits)
    }.handleError(_ => ("", "", 0))

  private def runGit(cwd: Path, args: String*): (Int, String) =
    val cmd = ("git" +: args).asJava
    val pb = new ProcessBuilder(cmd)
    pb.directory(cwd.toFile)
    pb.redirectErrorStream(true)
    val proc = pb.start()
    val out = new String(proc.getInputStream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
    val code = proc.waitFor()
    (code, out)

  private[tools] def formatHandBack(
    mode: SubagentMode,
    isolation: SubagentIsolation,
    durationMs: Long,
    worktreeInfo: Option[WorktreeResult],
    gitStatusShort: String,
    gitDiffStat: String,
    finalText: String
  ): String =
    val sb = new StringBuilder
    sb.append("[Subagent hand-back]\n")
    sb.append(s"mode: ${mode.wireName}\n")
    sb.append(s"isolation: ${isolation.wireName}\n")
    sb.append(s"durationMs: $durationMs\n")
    worktreeInfo.foreach { wt =>
      if wt.cleaned then sb.append("worktree: cleaned (no changes)\n")
      else
        sb.append(s"worktree: ${wt.path}\n")
        sb.append(s"branch: ${wt.branch}\n")
    }
    if gitStatusShort.trim.nonEmpty then
      sb.append("git status --short:\n")
      gitStatusShort.linesIterator.foreach(l => sb.append("  ").append(l).append('\n'))
    if gitDiffStat.trim.nonEmpty then
      sb.append("git diff --stat:\n")
      gitDiffStat.linesIterator.foreach(l => sb.append("  ").append(l).append('\n'))
    sb.append("---\n")
    sb.append(finalText.trim).append('\n')
    sb.append("[/Subagent hand-back]")
    sb.toString

  private def rootOf(ctx: ToolContext): String =
    ctx.rootSessionId.orElse(ctx.sessionId).getOrElse("")

  /**
   * 首条用户消息包装：等待纪律铁律（[[Defaults.NoSleepPollRule]]）→ 原文。
   *
   * report 块纪律行（[[Defaults.OutputBlockRule]]）**已回收**（等级泄露修复批
   * 2026-12-11，作者原令「后台智能体不需要有这个提示词」）：subagent 是后台智能体，
   * 它的产出是交接（agent-to-agent 全程不过滤），可见性由用户可见会话（root / temp /
   * ask）各自承担——指示词压进每个 subagent 首条消息属提示词泄露（与 delegate brief
   * / 节点脚注同批三处一并回收）。
   */
  private[tools] def promptWithRule(prompt: String): String =
    s"${Defaults.NoSleepPollRule}\n\n$prompt"

  private[tools] def promptWithWorkerRule(prompt: String): String =
    s"${Defaults.NoSleepPollRule}\n\n${DelegateTool.ResetHazardLine}\n\n$prompt"
end BlockingSubagent
