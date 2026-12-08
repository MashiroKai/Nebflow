package nebflow.core.project

import io.circe.Json
import io.circe.generic.auto.*
import io.circe.parser.decode
import io.circe.syntax.*
import nebflow.core.delegate.DelegateRegistry
import nebflow.shared.NebflowLogger

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths, StandardOpenOption}
import java.time.Instant
import scala.util.Try

/**
 * The only entry point for a separately accepted delivery; ordinary task completion is not acceptance.
 */
object DeliveryMergeCoordinator:

  final case class BranchPolicy(
    version: Int = 1,
    integrationLine: String,
    mergeOnComplete: Boolean = true,
    protectedTargets: List[String] = Nil,
    protectedPush: List[String] = List("*"),
    gateTier: String = "two-tier-format-affected-tests",
    acceptCheck: Option[String] = None
  )

  object BranchPolicy:
    given io.circe.Decoder[BranchPolicy] = io.circe.Decoder.instance { c =>
      for
        version <- c.downField("version").as[Option[Int]].map(_.getOrElse(1))
        integrationLine <- c.downField("integrationLine").as[String]
        mergeOnComplete <- c.downField("mergeOnComplete").as[Option[Boolean]].map(_.getOrElse(true))
        protectedTargets <- c.downField("protectedTargets").as[Option[List[String]]].map(_.getOrElse(Nil))
        protectedPush <- c.downField("protectedPush").as[Option[List[String]]].map(_.getOrElse(List("*")))
        gateTier <- c.downField("gateTier").as[Option[String]].map(_.getOrElse("two-tier-format-affected-tests"))
        acceptCheck <- c.downField("acceptCheck").as[Option[String]]
      yield BranchPolicy(version, integrationLine, mergeOnComplete, protectedTargets, protectedPush, gateTier, acceptCheck)
    }

  final case class DeliveryAccepted(
    taskId: String,
    worktreeId: String,
    project: String,
    sourceSha: String,
    sourceBranch: String,
    integrationLine: String,
    acceptedBy: String,
    policyVersion: Int
  )

  final case class Result(
    status: String,
    mergeSha: Option[String],
    detail: String,
    conflictFiles: List[String] = Nil,
    testNames: List[String] = Nil
  )

  private final case class Receipt(taskId: String, worktreeId: String, sourceSha: String)
  private val logger = NebflowLogger.forName("nebflow.delivery.merge")

  def matchesProtected(branch: String, patterns: List[String]): Boolean =
    patterns.exists(p => branch == p || (p.endsWith("*") && branch.startsWith(p.dropRight(1))))

  def resolvePolicy(root: Path, fallbackBase: Option[String]): Either[String, BranchPolicy] =
    val policyFile = root.resolve(".nebflow/branch-policy.json")
    if !Files.isRegularFile(policyFile) then
      val integration = fallbackBase.map(_.trim).filter(_.nonEmpty).getOrElse("main")
      Right(
        BranchPolicy(
          version = 1,
          integrationLine = integration,
          mergeOnComplete = true,
          protectedTargets = Nil,
          protectedPush = List("*"),
          gateTier = "two-tier-format-affected-tests",
          acceptCheck = None
        )
      )
    else
      decode[BranchPolicy](Files.readString(policyFile, StandardCharsets.UTF_8)) match
        case Left(err) => Left(s"invalid policy: ${err.getMessage}")
        case Right(p) if p.version != 1 => Left(s"unsupported branch policy version: ${p.version}")
        case Right(p) if p.integrationLine.trim.isEmpty => Left("integrationLine must be non-empty")
        case Right(p) => Right(p)

  private def extractFailedCases(output: String): List[String] =
    output.linesIterator
      .map(_.trim)
      .filter { line =>
        val lower = line.toLowerCase
        line.nonEmpty && (lower.contains("fail") || lower.contains("[error]") || line.startsWith("✗"))
      }
      .distinct
      .toList

  private def readReceipts(path: Path): Set[Receipt] =
    if !Files.isRegularFile(path) then Set.empty
    else
      Files.readAllLines(path, StandardCharsets.UTF_8).toArray.toList.flatMap { raw =>
        decode[Json](raw.toString).toOption.flatMap { row =>
          for
            task <- row.hcursor.get[String]("taskId").toOption
            worktree <- row.hcursor.get[String]("worktreeId").toOption
            sha <- row.hcursor.get[String]("sourceSha").toOption
          yield Receipt(task, worktree, sha)
        }
      }.toSet

  private def git(root: Path, args: List[String]): Either[String, String] =
    try
      val process = new ProcessBuilder(("git" :: "-C" :: root.toString :: args)*).redirectErrorStream(true).start()
      val output = new String(process.getInputStream.readAllBytes(), StandardCharsets.UTF_8).trim
      if process.waitFor() == 0 then Right(output) else Left(output)
    catch case e: Exception => Left(Option(e.getMessage).getOrElse(e.getClass.getSimpleName))

  private def runShell(dir: Path, command: String): (Int, String) =
    val isWindows = System.getProperty("os.name", "").toLowerCase.contains("win")
    val cmd = if isWindows then Seq("cmd", "/c", command) else Seq("sh", "-c", command)
    val process = new ProcessBuilder(cmd*).directory(dir.toFile).redirectErrorStream(true).start()
    val output = new String(process.getInputStream.readAllBytes(), StandardCharsets.UTF_8).trim
    (process.waitFor(), output)

  private def isManifestOnlyCheck(cmd: String): Boolean =
    val lower = cmd.toLowerCase
    lower.contains("--manifest-only") &&
      !lower.contains("&&") &&
      !lower.contains(";") &&
      !lower.contains("sbt") &&
      !lower.contains("testonly") &&
      !lower.contains("run-accept-gate")

  private def updateRegistryState(
    registryFile: Path,
    registry: io.circe.JsonObject,
    state: String,
    mergeSha: Option[String] = None,
    target: Option[String] = None,
    sourceSha: Option[String] = None,
    error: Option[String] = None,
    conflictFiles: List[String] = Nil,
    conflictResolution: Option[Json] = None
  ): Unit =
    var obj = registry.add("state", state.asJson)
    mergeSha.foreach(sha => obj = obj.add("merge_commit", sha.asJson).add("merge_completed_at", Instant.now().toString.asJson))
    target.foreach(t => obj = obj.add("merge_target", t.asJson))
    sourceSha.foreach(s => obj = obj.add("merge_source_tip", s.asJson))
    obj = error match
      case Some(err) => obj.add("merge_error", err.asJson)
      case None => obj.remove("merge_error")
    obj =
      if conflictFiles.nonEmpty then obj.add("conflict_files", conflictFiles.asJson)
      else obj.remove("conflict_files")
    obj = conflictResolution match
      case Some(cr) => obj.add("conflict_resolution", cr)
      case None => obj.remove("conflict_resolution")
    Try(Files.writeString(registryFile, Json.fromJsonObject(obj).noSpaces, StandardCharsets.UTF_8))
    ()

  def accept(workspace: Path, event: DeliveryAccepted, gateCommand: Option[String] = None): Result =
    val root = workspace.toAbsolutePath.normalize
    val registryFile = root.resolve(s".stand/registry/${event.worktreeId}.json")
    val eventsFile = root.resolve(".stand/registry/delivery-events.jsonl")
    if !Files.isRegularFile(registryFile) then return Result("rejected", None, "registered worktree missing")
    val registry = decode[Json](Files.readString(registryFile, StandardCharsets.UTF_8)).toOption
      .flatMap(_.asObject) match
      case Some(obj) => obj
      case None => return Result("rejected", None, "invalid worktree registry")
    val policy = resolvePolicy(root, registry("base_ref").flatMap(_.asString)) match
      case Left(err) => return Result("rejected", None, err)
      case Right(value) => value
    if event.acceptedBy != "engine-auto" && event.acceptedBy != "nebula" && event.acceptedBy != "author" then
      return Result("rejected", None, "invalid acceptedBy")
    val target = policy.integrationLine
    if matchesProtected(target, policy.protectedTargets) && event.acceptedBy != "author" then
      updateRegistryState(registryFile, registry, "needs_approval", target = Some(target), error = Some(s"protected target $target requires author confirmation"))
      return Result("approval_required", None, s"protected target $target requires author confirmation")
    if !policy.mergeOnComplete && event.acceptedBy == "engine-auto" then
      return Result("merge_disabled", None, "mergeOnComplete=false")
    val branch = registry("branch").flatMap(_.asString) match
      case Some(b) => b
      case None => return Result("rejected", None, "worktree branch missing")
    if event.integrationLine.nonEmpty && event.integrationLine != target then
      return Result("rejected", None, "event integration line does not match project policy")
    if branch != event.sourceBranch then
      return Result("rejected", None, "source branch does not match registered worktree")
    val task = registry("task_id").flatMap(_.asString).getOrElse("")
    if task != event.taskId then return Result("rejected", None, "task id does not match registered worktree")
    val sourceSha = git(root, List("rev-parse", s"refs/heads/$branch^{commit}")) match
      case Left(reason) => return Result("rejected", None, reason)
      case Right(sha) => sha
    if sourceSha != event.sourceSha then
      return Result("rejected", None, "source SHA changed; re-accept current delivery")
    if readReceipts(eventsFile).contains(Receipt(event.taskId, event.worktreeId, event.sourceSha)) then
      return Result("already_accepted", None, "idempotent delivery receipt already exists")

    val baseSha = git(root, List("rev-parse", "--verify", s"refs/heads/$target^{commit}")) match
      case Left(reason) => return Result("target_missing", None, reason)
      case Right(sha) => sha

    val effectiveGateCmd = gateCommand.orElse(policy.acceptCheck).map(_.trim).filter(_.nonEmpty)
    if effectiveGateCmd.isEmpty || effectiveGateCmd.exists(isManifestOnlyCheck) then
      val msg = "acceptCheck / gateCommand with behavior tests is required; manifest-only or missing gate cannot merge"
      updateRegistryState(registryFile, registry, "gate_not_configured", target = Some(target), error = Some(msg))
      return Result("gate_not_configured", None, msg)

    val temp = Files.createTempDirectory("stand-delivery-merge-")
    val mergeRoot = temp.resolve("tree")
    git(root, List("worktree", "add", "--detach", mergeRoot.toString, baseSha)) match
      case Left(reason) => return Result("rejected", None, s"temporary worktree failed: $reason")
      case Right(_) => ()

    def cleanup(dir: Path): Unit =
      git(root, List("worktree", "remove", "--force", dir.toString))
      ()

    git(mergeRoot, List("merge", "--no-ff", "--no-edit", branch)) match
      case Left(reason) =>
        val files = git(mergeRoot, List("diff", "--name-only", "--diff-filter=U")).toOption.getOrElse("").linesIterator.filter(_.nonEmpty).toList
        git(mergeRoot, List("merge", "--abort"))
        cleanup(mergeRoot)
        val conflictPkg = SpecConflictMapper.mapConflicts(root, files, target, baseSha, branch)
        val detailWithSpec = s"$reason\nconflictResolution=${conflictPkg.toJson.noSpaces}"
        updateRegistryState(
          registryFile,
          registry,
          "conflict_pending",
          target = Some(target),
          error = Some(reason),
          conflictFiles = files,
          conflictResolution = Some(conflictPkg.toJson)
        )
        TaskLedgerStore.open().recordDeliveryAcceptedSync(
          event.taskId, event.worktreeId, event.project, sourceSha, branch, target, event.acceptedBy, policy.version,
          policy.gateTier, "conflict", baseSha, None, "conflict_pending", files
        )
        return Result("conflict_pending", None, detailWithSpec, conflictFiles = files)
      case Right(_) => ()

    SpecRegressionGate.detectGitSpecWeakening(mergeRoot, baseSha) match
      case Some(weak) =>
        cleanup(mergeRoot)
        updateRegistryState(registryFile, registry, "spec_weakened", target = Some(target), error = Some(weak.detail))
        TaskLedgerStore.open().recordDeliveryAcceptedSync(
          event.taskId, event.worktreeId, event.project, sourceSha, branch, target, event.acceptedBy, policy.version,
          policy.gateTier, s"spec-weakened:${weak.reasonCode}", baseSha, None, "spec_weakened", Nil
        )
        return Result("spec_weakened", None, weak.detail, testNames = weak.weakenedAssertions ++ weak.unexecutedConstraints)
      case None => ()

    val cmd = effectiveGateCmd.get
    val (exit, output) = runShell(mergeRoot, cmd)
    val gateResult =
      if exit == 0 then "strict-passed"
      else
        val mergeFailures = extractFailedCases(output)
        val baselineDir = temp.resolve("baseline")
        git(root, List("worktree", "add", "--detach", baselineDir.toString, baseSha)) match
          case Left(_) =>
            cleanup(mergeRoot)
            updateRegistryState(registryFile, registry, "new_red_blocked", target = Some(target), error = Some(output))
            TaskLedgerStore.open().recordDeliveryAcceptedSync(
              event.taskId, event.worktreeId, event.project, sourceSha, branch, target, event.acceptedBy, policy.version,
              policy.gateTier, "new-red", baseSha, None, "new_red_blocked", Nil
            )
            return Result("new_red_blocked", None, output, testNames = mergeFailures)
          case Right(_) =>
            val (baseExit, baseOut) = runShell(baselineDir, cmd)
            cleanup(baselineDir)
            if baseExit != 0 then
              val baselineFailures = extractFailedCases(baseOut)
              cleanup(mergeRoot)
              val incidentMsg = s"INCIDENT: baseline ${baseSha.take(12)} is red; strict gate halts without silent exemption: $baseOut"
              updateRegistryState(registryFile, registry, "baseline_red_incident", target = Some(target), error = Some(incidentMsg))
              TaskLedgerStore.open().recordDeliveryAcceptedSync(
                event.taskId, event.worktreeId, event.project, sourceSha, branch, target, event.acceptedBy, policy.version,
                policy.gateTier, s"baseline-red-incident:${baselineFailures.mkString(";")}", baseSha, None, "baseline_red_incident", Nil
              )
              return Result("baseline_red_incident", None, incidentMsg, testNames = baselineFailures)
            else
              cleanup(mergeRoot)
              updateRegistryState(registryFile, registry, "new_red_blocked", target = Some(target), error = Some(output))
              TaskLedgerStore.open().recordDeliveryAcceptedSync(
                event.taskId, event.worktreeId, event.project, sourceSha, branch, target, event.acceptedBy, policy.version,
                policy.gateTier, s"new-red:${mergeFailures.mkString(";")}", baseSha, None, "new_red_blocked", Nil
              )
              return Result("new_red_blocked", None, output, testNames = mergeFailures)

    val mergeSha = git(mergeRoot, List("rev-parse", "HEAD")) match
      case Left(reason) => cleanup(mergeRoot); return Result("rejected", None, reason)
      case Right(sha) => sha

    if git(root, List("rev-parse", "--verify", s"refs/heads/$target^{commit}")).toOption.forall(_ != baseSha) then
      cleanup(mergeRoot)
      return Result("target_changed", None, "integration target moved during validation")

    git(root, List("update-ref", s"refs/heads/$target", mergeSha, baseSha)) match
      case Left(reason) => cleanup(mergeRoot); return Result("target_changed", None, reason)
      case Right(_) => ()

    cleanup(mergeRoot)

    // Clean the source worktree only if it is under .stand/worktrees and clean; keep source branch.
    val sourceWtDir = root.resolve(".stand/worktrees").resolve(event.worktreeId)
    if Files.isDirectory(sourceWtDir) && git(sourceWtDir, List("status", "--porcelain")).toOption.exists(_.isEmpty) then
      git(root, List("worktree", "remove", sourceWtDir.toString))

    val receipt = Json.obj(
      "kind" -> "delivery-accepted".asJson,
      "at" -> Instant.now().toString.asJson,
      "taskId" -> event.taskId.asJson,
      "worktreeId" -> event.worktreeId.asJson,
      "project" -> event.project.asJson,
      "sourceSha" -> sourceSha.asJson,
      "sourceBranch" -> branch.asJson,
      "integrationLine" -> target.asJson,
      "acceptedBy" -> event.acceptedBy.asJson,
      "policyVersion" -> policy.version.asJson,
      "gateTier" -> policy.gateTier.asJson,
      "gateResult" -> gateResult.asJson,
      "targetBaseSha" -> baseSha.asJson,
      "mergeSha" -> mergeSha.asJson,
      "status" -> "merged".asJson
    )
    Files.createDirectories(eventsFile.getParent)
    updateRegistryState(
      registryFile,
      registry,
      "merged",
      mergeSha = Some(mergeSha),
      target = Some(target),
      sourceSha = Some(sourceSha)
    )
    Files.writeString(
      eventsFile,
      receipt.noSpaces + "\n",
      StandardCharsets.UTF_8,
      StandardOpenOption.CREATE,
      StandardOpenOption.APPEND
    )
    val stored = TaskLedgerStore.open().recordDeliveryAcceptedSync(
      event.taskId, event.worktreeId, event.project, sourceSha, branch, target, event.acceptedBy, policy.version,
      policy.gateTier, gateResult, baseSha, Some(mergeSha), "merged", Nil
    )
    if stored.isLeft then
      Result("merged_ledger_pending", Some(mergeSha), stored.left.toOption.map(_.message).getOrElse("task history append failed"))
    else
      Result("merged", Some(mergeSha), receipt.noSpaces)

  private def findRegisteredWorktree(root: Path, taskId: String, branchHint: Option[String]): Option[(String, Path, io.circe.JsonObject)] =
    val regDir = root.resolve(".stand/registry")
    if !Files.isDirectory(regDir) then None
    else
      val stream = Files.list(regDir)
      try
        stream.toArray
          .map(_.asInstanceOf[Path])
          .filter(_.toString.endsWith(".json"))
          .flatMap { path =>
            decode[Json](Files.readString(path, StandardCharsets.UTF_8)).toOption
              .flatMap(_.asObject)
              .filter { obj =>
                obj("task_id").flatMap(_.asString).contains(taskId) &&
                branchHint.forall(b => obj("branch").flatMap(_.asString).contains(b))
              }
              .map { obj =>
                val wt = obj("wt").flatMap(_.asString).getOrElse(path.getFileName.toString.stripSuffix(".json"))
                (wt, path, obj)
              }
          }
          .headOption
      finally stream.close()

  /**
   * Auto-emit delivery-accepted when a delegate completes cleanly with:
   * 1) terminal completed; 2) registered worktree & branch with ahead > 0;
   * 3) policy mergeOnComplete=true & non-protected target; 4) delivery check passed.
   */
  def tryAutoAcceptOnDelegateCompleted(rec: DelegateRegistry.Record): Option[Result] =
    for
      taskId <- rec.taskId.map(_.trim).filter(_.nonEmpty)
      project <- rec.project.map(_.trim).filter(_.nonEmpty)
    yield
      val root = Paths.get(rec.projectWorkspace.getOrElse(rec.cwd)).toAbsolutePath.normalize
      val explicitWt = rec.worktree.map(p => Paths.get(p).getFileName.toString).filter(_.nonEmpty)
      val found = explicitWt
        .flatMap { wt =>
          val p = root.resolve(s".stand/registry/$wt.json")
          if Files.isRegularFile(p) then
            decode[Json](Files.readString(p, StandardCharsets.UTF_8)).toOption.flatMap(_.asObject).map(obj => (wt, p, obj))
          else None
        }
        .orElse(findRegisteredWorktree(root, taskId, rec.branch))

      found match
        case None =>
          Result("awaiting_acceptance", None, "no registered worktree for task")
        case Some((wtId, regPath, regObj)) =>
          val branch = regObj("branch").flatMap(_.asString).orElse(rec.branch).getOrElse("")
          if branch.isEmpty then Result("awaiting_acceptance", None, "worktree has no branch")
          else
            resolvePolicy(root, regObj("base_ref").flatMap(_.asString).orElse(rec.baseBranch)) match
              case Left(err) => Result("rejected", None, err)
              case Right(policy) =>
                val target = policy.integrationLine
                val ahead = git(root, List("rev-list", "--count", s"refs/heads/$target..refs/heads/$branch")).toOption.flatMap(_.toIntOption).getOrElse(0)
                if ahead <= 0 then
                  Result("awaiting_acceptance", None, "no commits ahead of integration line")
                else if matchesProtected(target, policy.protectedTargets) then
                  updateRegistryState(regPath, regObj, "needs_approval", target = Some(target), error = Some(s"protected target $target requires author confirmation"))
                  Result("approval_required", None, s"protected target $target requires author confirmation")
                else if !policy.mergeOnComplete then
                  updateRegistryState(regPath, regObj, "awaiting_acceptance", target = Some(target))
                  Result("merge_disabled", None, "mergeOnComplete=false")
                else
                  git(root, List("rev-parse", s"refs/heads/$branch^{commit}")) match
                    case Left(err) => Result("rejected", None, err)
                    case Right(sourceSha) =>
                      val ev = DeliveryAccepted(taskId, wtId, project, sourceSha, branch, target, "engine-auto", policy.version)
                      val res = accept(root, ev)
                      logger.info(s"auto-accept for delegate=${rec.id} task=$taskId wt=$wtId status=${res.status}")
                      res
