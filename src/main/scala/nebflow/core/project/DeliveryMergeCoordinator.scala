package nebflow.core.project

import io.circe.Json
import io.circe.parser.decode
import io.circe.syntax.*

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, StandardOpenOption}
import java.time.Instant
import scala.util.Try

/** The only entry point for a separately accepted delivery; ordinary task completion is not acceptance. */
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
  final case class Result(status: String, mergeSha: Option[String], detail: String, conflictFiles: List[String] = Nil)
  private final case class Receipt(taskId: String, worktreeId: String, sourceSha: String)

  private def matches(branch: String, patterns: List[String]): Boolean =
    patterns.exists(p => branch == p || (p.endsWith("*") && branch.startsWith(p.dropRight(1))))

  private def readReceipts(path: Path): Set[Receipt] =
    if !Files.isRegularFile(path) then Set.empty
    else
      Files.readAllLines(path, StandardCharsets.UTF_8).toArray.toList.flatMap { raw =>
        val line = raw.toString
        decode[Json](line).toOption.flatMap { row =>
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

  def accept(workspace: Path, event: DeliveryAccepted, gateCommand: Option[String] = None): Result =
    val root = workspace.toAbsolutePath.normalize
    val policyFile = root.resolve(".nebflow/branch-policy.json")
    val registryFile = root.resolve(s".stand/registry/${event.worktreeId}.json")
    val eventsFile = root.resolve(".stand/registry/delivery-events.jsonl")
    if !Files.isRegularFile(policyFile) then return Result("rejected", None, "project policy missing")
    if !Files.isRegularFile(registryFile) then return Result("rejected", None, "registered worktree missing")
    val policy = decode[BranchPolicy](Files.readString(policyFile, StandardCharsets.UTF_8)) match
      case Left(err) => return Result("rejected", None, s"invalid policy: ${err.getMessage}")
      case Right(value) => value
    if event.acceptedBy != "engine-auto" && event.acceptedBy != "nebula" && event.acceptedBy != "author" then
      return Result("rejected", None, "invalid acceptedBy")
    val target = policy.integrationLine
    if matches(target, policy.protectedTargets) && event.acceptedBy != "author" then
      return Result("approval_required", None, s"protected target $target requires author confirmation")
    if !policy.mergeOnComplete && event.acceptedBy == "engine-auto" then
      return Result("merge_disabled", None, "mergeOnComplete=false")
    val registry = decode[Json](Files.readString(registryFile, StandardCharsets.UTF_8)).toOption.flatMap(_.asObject).getOrElse(return Result("rejected", None, "invalid worktree registry"))
    val branch = registry("branch").flatMap(_.asString).getOrElse(return Result("rejected", None, "worktree branch missing"))
    if event.integrationLine.nonEmpty && event.integrationLine != target then return Result("rejected", None, "event integration line does not match project policy")
    if branch != event.sourceBranch then return Result("rejected", None, "source branch does not match registered worktree")
    val task = registry("task_id").flatMap(_.asString).getOrElse("")
    if task != event.taskId then return Result("rejected", None, "task id does not match registered worktree")
    val sourceSha = git(root, List("rev-parse", s"refs/heads/$branch^{commit}")) match
      case Left(reason) => return Result("rejected", None, reason)
      case Right(sha) => sha
    if sourceSha != event.sourceSha then return Result("rejected", None, "source SHA changed; re-accept current delivery")
    val prior = readReceipts(eventsFile).contains(Receipt(event.taskId, event.worktreeId, event.sourceSha))
    if prior then return Result("already_accepted", None, "idempotent delivery receipt already exists")
    val gateBaseline = git(root, List("rev-parse", "--verify", s"refs/heads/$target^{commit}")).toOption.getOrElse("")
    val baseSha = git(root, List("rev-parse", "--verify", s"refs/heads/$target^{commit}")) match
      case Left(reason) => return Result("target_missing", None, reason)
      case Right(sha) => sha
    val temp = Files.createTempDirectory("stand-delivery-merge-")
    val mergeRoot = temp.resolve("tree")
    git(root, List("worktree", "add", "--detach", mergeRoot.toString, baseSha)) match
      case Left(reason) => return Result("rejected", None, s"temporary worktree failed: $reason")
      case Right(_) => ()
    def cleanup(): Unit = { git(root, List("worktree", "remove", "--force", mergeRoot.toString)); () }
    git(mergeRoot, List("merge", "--no-ff", "--no-edit", branch)) match
      case Left(reason) =>
        val files = git(mergeRoot, List("diff", "--name-only", "--diff-filter=U")).toOption.getOrElse("").linesIterator.filter(_.nonEmpty).toList
        git(mergeRoot, List("merge", "--abort")); cleanup()
        return Result("conflict_pending", None, reason, files)
      case Right(_) => ()
    val command = gateCommand.orElse(policy.acceptCheck)
    val gateResult = command match
      case None => "not-configured"
      case Some(cmd) =>
        val parts = cmd.split("\\s+").toList
        val process = new ProcessBuilder(parts*).directory(mergeRoot.toFile).redirectErrorStream(true).start()
        val output = new String(process.getInputStream.readAllBytes(), StandardCharsets.UTF_8)
        if process.waitFor() == 0 then
          val baseline = Files.createTempDirectory("stand-merge-baseline-").resolve("baseline")
          git(root, List("worktree", "add", "--detach", baseline.toString, gateBaseline))
          val baselineProcess = new ProcessBuilder(parts*).directory(baseline.toFile).redirectErrorStream(true).start()
          val baselineOutput = new String(baselineProcess.getInputStream.readAllBytes(), StandardCharsets.UTF_8)
          val baselineExit = baselineProcess.waitFor()
          git(root, List("worktree", "remove", "--force", baseline.toString))
          if baselineExit != 0 then s"passed; baseline-red(${gateBaseline.take(12)}): ${baselineOutput.linesIterator.filter(_.toLowerCase.contains("fail")).mkString("; ")}"
          else "passed"
        else
          cleanup()
          return Result("new_red_blocked", None, output.trim)
    val mergeSha = git(mergeRoot, List("rev-parse", "HEAD")) match
      case Left(reason) => cleanup(); return Result("rejected", None, reason)
      case Right(sha) => sha
    if git(root, List("rev-parse", "--verify", s"refs/heads/$target^{commit}")).toOption.forall(_ != baseSha) then
      cleanup(); return Result("target_changed", None, "integration target moved during validation")
    git(root, List("update-ref", s"refs/heads/$target", mergeSha, baseSha)) match
      case Left(reason) => cleanup(); return Result("target_changed", None, reason)
      case Right(_) => ()
    cleanup()
    val receipt = Json.obj(
      "kind" -> "delivery-accepted".asJson, "at" -> Instant.now().toString.asJson,
      "taskId" -> event.taskId.asJson, "worktreeId" -> event.worktreeId.asJson, "project" -> event.project.asJson,
      "sourceSha" -> sourceSha.asJson, "sourceBranch" -> branch.asJson, "integrationLine" -> target.asJson,
      "acceptedBy" -> event.acceptedBy.asJson, "policyVersion" -> policy.version.asJson,
      "gateTier" -> policy.gateTier.asJson, "gateResult" -> gateResult.asJson,
      "targetBaseSha" -> baseSha.asJson, "mergeSha" -> mergeSha.asJson, "status" -> "merged".asJson
    )
    val stored = TaskLedgerStore.open().recordDeliveryAcceptedSync(
      event.taskId, event.worktreeId, event.project, sourceSha, branch, target, event.acceptedBy, policy.version,
      policy.gateTier, gateResult, baseSha, Some(mergeSha), "merged", Nil
    )
    Files.createDirectories(eventsFile.getParent)
    Files.writeString(registryFile, Json.fromJsonObject(registry.add("merge_commit", mergeSha.asJson).add("merge_target", target.asJson).add("merge_source_tip", sourceSha.asJson).add("merge_completed_at", Instant.now().toString.asJson)).noSpaces, StandardCharsets.UTF_8)
    Files.writeString(eventsFile, receipt.noSpaces + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND)
    val stored = TaskLedgerStore.open().recordDeliveryAcceptedSync(
      event.taskId, event.worktreeId, event.project, sourceSha, branch, target, event.acceptedBy, policy.version,
      policy.gateTier, gateResult, baseSha, Some(mergeSha), "merged", Nil
    )
    if stored.isLeft then Result("merged_ledger_pending", Some(mergeSha), stored.left.toOption.map(_.getMessage).getOrElse("task history append failed"))
    else Result("merged", Some(mergeSha), receipt.noSpaces)
