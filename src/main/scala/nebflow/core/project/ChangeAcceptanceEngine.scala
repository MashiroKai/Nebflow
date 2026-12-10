// scalafix:off DisableSyntax.return
package nebflow.core.project

import io.circe.Json
import io.circe.parser.decode
import io.circe.syntax.*
import nebflow.core.delegate.DelegateRegistry
import nebflow.core.project.ChangeQueueModels.*
import nebflow.shared.NebflowLogger

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

import scala.util.Try

object ChangeAcceptanceEngine:
  private val logger = NebflowLogger.forName("nebflow.change.acceptance")

  final case class SubmitInput(
    repoId: String,
    project: String,
    taskId: String,
    worktreeId: String,
    originDevice: String,
    workspaceId: String,
    targetRef: String,
    sourceBranch: String,
    sourceSha: String,
    specId: String,
    constraints: List[ConstraintAssertion],
    idempotencyKey: String,
    note: Option[String] = None,
    specRefs: List[SpecRef] = Nil,
    submittedBy: String = ""
  )

  final case class EnsuredWorkspace(
    worktreeId: String,
    worktreePath: String,
    sourceBranch: String,
    baseSha: String,
    targetLine: String,
    policyRevision: Int,
    repoId: String,
    binding: TaskBinding
  )

  final case class SubmitAck(
    change: ChangeRequest,
    idempotentReplay: Boolean,
    enqueued: Boolean
  )

  final case class ConstraintEvalOutcome(
    passed: Boolean,
    reasonCode: String,
    detail: String,
    newFailures: List[String] = Nil,
    existingFailures: List[String] = Nil,
    fixedFailures: List[String] = Nil,
    unknownFailures: List[String] = Nil,
    unexecutedConstraints: List[String] = Nil
  )

  final case class LandingOutcome(
    status: String,
    reasonCode: String,
    detail: String,
    candidateSha: Option[String] = None,
    conflictFiles: List[String] = Nil,
    receipt: Option[DeliveryReceipt] = None,
    cleanupJob: Option[CleanupJob] = None
  )

  def normalizeFullRef(ref: String): String =
    val trimmed = ref.trim
    if trimmed.startsWith("refs/") then trimmed else s"refs/heads/$trimmed"

  def shortBranchName(ref: String): String =
    val norm = normalizeFullRef(ref)
    if norm.startsWith("refs/heads/") then norm.stripPrefix("refs/heads/") else norm

  def queueKeyFor(repoId: String, targetRef: String): String =
    s"$repoId::${normalizeFullRef(targetRef)}"

  def isolatedCacheDir(workspace: Path, worktreeId: String): Path =
    workspace.toAbsolutePath.normalize.resolve(".stand/tmp").resolve(worktreeId).resolve("cache")

  private def git(dir: Path, args: List[String]): Either[String, String] =
    try
      val process = new ProcessBuilder(("git" :: "-C" :: dir.toString :: args)*).redirectErrorStream(true).start()
      val output = new String(process.getInputStream.readAllBytes(), StandardCharsets.UTF_8).trim
      if process.waitFor() == 0 then Right(output) else Left(output)
    catch case e: Exception => Left(Option(e.getMessage).getOrElse(e.getClass.getSimpleName))

  private def contentDigest(input: SubmitInput): String =
    val specRefsStr = input.specRefs
      .map(r => s"${r.specId}:${r.op.value}:${r.retiredByOpenSpec.getOrElse("")}")
      .mkString(",")
    val payload = List(
      input.repoId,
      normalizeFullRef(input.targetRef),
      input.taskId,
      input.worktreeId,
      input.sourceBranch,
      input.sourceSha,
      input.specId,
      input.constraints.map(c => s"${c.specId}:${c.assertionId}:${c.testSelector}:${c.required}:${c.retiredBySpec.getOrElse("")}").mkString(","),
      specRefsStr,
      input.submittedBy
    ).mkString("|")
    MessageDigest.getInstance("SHA-256").digest(payload.getBytes(StandardCharsets.UTF_8)).take(16).map("%02x".format(_)).mkString

  def bindTask(
    store: ChangeQueueStore,
    taskId: String,
    repoId: String,
    originDevice: String,
    workspaceId: String,
    worktreePath: Option[String],
    branch: Option[String],
    baseSha: Option[String],
    lifecycle: String,
    owner: String,
    bindingId: String = "",
    delegate: String = "",
    worktreeId: String = "",
    targetLine: String = "",
    policyRevision: Int = 1,
    state: String = "active"
  ): Either[String, TaskBinding] =
    val resolvedBindingId = if bindingId.nonEmpty then bindingId else s"bind-$taskId-${UUID.randomUUID().toString.take(8)}"
    val resolvedWtId = if worktreeId.nonEmpty then worktreeId else workspaceId
    val resolvedPath = worktreePath.getOrElse("")
    val resolvedBranch = branch.getOrElse("")
    store.getBinding(taskId) match
      case Some(existing) =>
        if existing.repoId != repoId || existing.originDevice != originDevice then
          Left(s"TASK_BINDING_CONFLICT: task=$taskId bound to repo=${existing.repoId} device=${existing.originDevice}")
        else
          val updated = existing.copy(
            workspaceId = workspaceId,
            worktreePath = worktreePath.orElse(existing.worktreePath),
            branch = branch.orElse(existing.branch),
            baseSha = baseSha.orElse(existing.baseSha),
            lifecycle = lifecycle,
            updatedAt = Instant.now().toString,
            bindingId = if existing.bindingId.nonEmpty then existing.bindingId else resolvedBindingId,
            delegate = if delegate.nonEmpty then delegate else existing.delegate,
            worktreeId = if resolvedWtId.nonEmpty then resolvedWtId else existing.worktreeId,
            path = if resolvedPath.nonEmpty then resolvedPath else existing.path,
            sourceBranch = if resolvedBranch.nonEmpty then resolvedBranch else existing.sourceBranch,
            targetLine = if targetLine.nonEmpty then targetLine else existing.targetLine,
            policyRevision = if policyRevision > 0 then policyRevision else existing.policyRevision,
            state = state
          )
          store.saveBinding(updated).map(_ => updated)
      case None =>
        val binding = TaskBinding(
          taskId = taskId,
          repoId = repoId,
          originDevice = originDevice,
          workspaceId = workspaceId,
          worktreePath = worktreePath,
          branch = branch,
          baseSha = baseSha,
          lifecycle = lifecycle,
          owner = owner,
          updatedAt = Instant.now().toString,
          bindingId = resolvedBindingId,
          delegate = delegate,
          worktreeId = resolvedWtId,
          path = resolvedPath,
          sourceBranch = resolvedBranch,
          targetLine = targetLine,
          policyRevision = policyRevision,
          state = state
        )
        store.saveBinding(binding).map(_ => binding)

  /**
   * Binding Service (single writer): create managed worktree from targetLine tip (never HEAD)
   * and persist TaskBinding + .stand/registry/<wt>.json once.
   */
  def ensureWorkspace(
    repoWorkspace: Path,
    taskId: String,
    delegateId: String,
    originDevice: String = "local",
    owner: String = "stand"
  ): Either[String, EnsuredWorkspace] =
    val root = repoWorkspace.toAbsolutePath.normalize
    val store = new ChangeQueueStore(root)
    val delegateAddr = if delegateId.startsWith("delegate:") then delegateId else s"delegate:$delegateId"
    val rawDelegateId = delegateId.stripPrefix("delegate:")

    DeliveryMergeCoordinator.resolvePolicy(root, None).flatMap { policy =>
      val targetLine = policy.integrationLine
      val baseShaOpt =
        git(root, List("rev-parse", "--verify", s"refs/heads/$targetLine^{commit}")).toOption
          .orElse(git(root, List("rev-parse", "--verify", s"refs/remotes/origin/$targetLine^{commit}")).toOption)
          .orElse(git(root, List("rev-parse", "--verify", s"$targetLine^{commit}")).toOption)

      baseShaOpt match
        case None =>
          Left(s"TARGET_LINE_NOT_FOUND: integrationLine '$targetLine' could not be resolved in $root")
        case Some(baseSha) =>
          val repoId = git(root, List("remote", "get-url", "origin")).toOption
            .map(_.trim)
            .filter(_.nonEmpty)
            .getOrElse(root.toString.replace('\\', '/'))

          store.getBinding(taskId).filter(b => b.state == "active" && b.path.nonEmpty && Files.isDirectory(Path.of(b.path))) match
            case Some(existing) =>
              Right(
                EnsuredWorkspace(
                  worktreeId = existing.worktreeId,
                  worktreePath = existing.path,
                  sourceBranch = existing.sourceBranch,
                  baseSha = existing.baseSha.getOrElse(baseSha),
                  targetLine = if existing.targetLine.nonEmpty then existing.targetLine else targetLine,
                  policyRevision = existing.policyRevision,
                  repoId = existing.repoId,
                  binding = existing
                )
              )
            case None =>
              val safeTask = taskId.replaceAll("[^A-Za-z0-9._-]", "_")
              val suffix = rawDelegateId.takeRight(8).replaceAll("[^A-Za-z0-9._-]", "_")
              val worktreeId = s"task-$safeTask-$suffix"
              val worktreePath = root.resolve(".stand/worktrees").resolve(worktreeId).toAbsolutePath.normalize
              val sourceBranch = s"delegate/$rawDelegateId"
              Files.createDirectories(worktreePath.getParent)
              val wtAddRes =
                if Files.isDirectory(worktreePath) then Right("reused")
                else git(root, List("worktree", "add", "-b", sourceBranch, worktreePath.toString, baseSha))

              wtAddRes.flatMap { _ =>
                val bindingId = s"bind-$safeTask-${UUID.randomUUID().toString.take(8)}"
                bindTask(
                  store = store,
                  taskId = taskId,
                  repoId = repoId,
                  originDevice = originDevice,
                  workspaceId = worktreeId,
                  worktreePath = Some(worktreePath.toString),
                  branch = Some(sourceBranch),
                  baseSha = Some(baseSha),
                  lifecycle = "active",
                  owner = owner,
                  bindingId = bindingId,
                  delegate = delegateAddr,
                  worktreeId = worktreeId,
                  targetLine = targetLine,
                  policyRevision = policy.version,
                  state = "active"
                ).map { binding =>
                  val regDir = root.resolve(".stand/registry")
                  Files.createDirectories(regDir)
                  val regFile = regDir.resolve(s"$worktreeId.json")
                  val regJson = Json.obj(
                    "wt" -> worktreeId.asJson,
                    "path" -> worktreePath.toString.asJson,
                    "branch" -> sourceBranch.asJson,
                    "base_ref" -> targetLine.asJson,
                    "base_sha" -> baseSha.asJson,
                    "task_id" -> taskId.asJson,
                    "binding_id" -> binding.bindingId.asJson,
                    "delegate" -> delegateAddr.asJson,
                    "target_line" -> targetLine.asJson,
                    "policy_revision" -> policy.version.asJson,
                    "state" -> "active".asJson,
                    "created_at" -> Instant.now().toString.asJson
                  )
                  Try(Files.writeString(regFile, regJson.spaces2, StandardCharsets.UTF_8))
                  EnsuredWorkspace(
                    worktreeId = worktreeId,
                    worktreePath = worktreePath.toString,
                    sourceBranch = sourceBranch,
                    baseSha = baseSha,
                    targetLine = targetLine,
                    policyRevision = policy.version,
                    repoId = repoId,
                    binding = binding
                  )
                }
              }
    }

  def releaseBinding(workspace: Path, taskId: String): Either[String, TaskBinding] =
    val root = workspace.toAbsolutePath.normalize
    val store = new ChangeQueueStore(root)
    store.getBinding(taskId) match
      case None => Left(s"TASK_BINDING_NOT_FOUND: $taskId")
      case Some(existing) =>
        val released = existing.copy(
          lifecycle = "completed",
          state = "released",
          updatedAt = Instant.now().toString
        )
        store.saveBinding(released).map { _ =>
          if existing.worktreeId.nonEmpty then
            val regFile = root.resolve(".stand/registry").resolve(s"${existing.worktreeId}.json")
            if Files.isRegularFile(regFile) then
              Try {
                val raw = Files.readString(regFile, StandardCharsets.UTF_8)
                decode[Json](raw).toOption.flatMap(_.asObject).foreach { obj =>
                  val updated = obj.add("state", "released".asJson).add("released_at", Instant.now().toString.asJson)
                  Files.writeString(regFile, Json.fromJsonObject(updated).spaces2, StandardCharsets.UTF_8)
                }
              }
          released
        }

  /**
   * SI-03 & GIT-HANDOFF-01: Persist ChangeRequest durably before returning ACK.
   * Never touches any authoritative Git ref.
   */
  def submitChange(workspace: Path, input: SubmitInput): Either[String, SubmitAck] =
    val store = new ChangeQueueStore(workspace)
    val fullTarget = normalizeFullRef(input.targetRef)
    val qKey = queueKeyFor(input.repoId, fullTarget)
    val now = Instant.now().toString
    val digest = contentDigest(input)

    val existingByKey = store.listChanges().find(_.revisions.exists(_.idempotencyKey == input.idempotencyKey))
    existingByKey match
      case Some(existing) =>
        val matchedRev = existing.revisions.find(_.idempotencyKey == input.idempotencyKey).get
        val existingInput = SubmitInput(
          existing.repoId,
          existing.project,
          existing.taskId,
          existing.worktreeId,
          matchedRev.originDevice,
          "",
          existing.targetRef,
          matchedRev.sourceBranch,
          matchedRev.sourceSha,
          matchedRev.specId,
          matchedRev.constraints,
          matchedRev.idempotencyKey,
          matchedRev.note,
          matchedRev.specRefs,
          matchedRev.submittedBy
        )
        if contentDigest(existingInput) == digest then
          Right(SubmitAck(existing, idempotentReplay = true, enqueued = true))
        else
          Left(s"IDEMPOTENCY_CONFLICT: key=${input.idempotencyKey} already used with different payload")
      case None =>
        val changeId = s"chg-${UUID.randomUUID().toString.take(8)}"
        val resolvedSubmittedBy =
          if input.submittedBy.nonEmpty then input.submittedBy
          else store.getBinding(input.taskId).map(_.delegate).filter(_.nonEmpty).getOrElse("")
        val rev = ChangeRevision(
          revision = 1,
          idempotencyKey = input.idempotencyKey,
          specId = input.specId,
          constraints = input.constraints,
          sourceBranch = input.sourceBranch,
          sourceSha = input.sourceSha,
          originDevice = input.originDevice,
          submittedAt = now,
          note = input.note,
          specRefs = input.specRefs,
          submittedBy = resolvedSubmittedBy
        )
        val change = ChangeRequest(
          changeId = changeId,
          repoId = input.repoId,
          targetRef = fullTarget,
          taskId = input.taskId,
          worktreeId = input.worktreeId,
          project = input.project,
          currentRevision = 1,
          revisions = List(rev),
          status = ChangeStatus.Queued,
          reasonCode = "QUEUED",
          detail = s"Enqueued for $fullTarget (shadow/queue-first, ref untouched)",
          updatedAt = now
        )
        val queue = store.getQueue(qKey).getOrElse(
          TargetQueue(
            queueKey = qKey,
            repoId = input.repoId,
            targetRef = fullTarget,
            activeRound = None,
            activeChangeId = None,
            activeRevision = None,
            leaseExpiresAtMs = None,
            pendingChangeIds = Nil
          )
        )
        val updatedQueue = queue.copy(pendingChangeIds = queue.pendingChangeIds :+ changeId)
        for
          _ <- store.saveChange(change)
          _ <- store.saveQueue(updatedQueue)
        yield SubmitAck(change, idempotentReplay = false, enqueued = true)

  def reviseChange(
    workspace: Path,
    changeId: String,
    sourceBranch: String,
    sourceSha: String,
    specId: String,
    constraints: List[ConstraintAssertion],
    idempotencyKey: String,
    originDevice: String,
    note: Option[String] = None,
    specRefs: List[SpecRef] = Nil,
    submittedBy: String = ""
  ): Either[String, ChangeRequest] =
    val store = new ChangeQueueStore(workspace)
    store.getChange(changeId) match
      case None => Left(s"CHANGE_NOT_FOUND: $changeId")
      case Some(existing) =>
        if existing.status == ChangeStatus.Landed || existing.status == ChangeStatus.Cancelled then
          Left(s"INVALID_STATE: cannot revise ${existing.status.value} change $changeId")
        else
          val nextRev = existing.currentRevision + 1
          val resolvedSubmittedBy =
            if submittedBy.nonEmpty then submittedBy
            else store.getBinding(existing.taskId).map(_.delegate).filter(_.nonEmpty).getOrElse("")
          val rev = ChangeRevision(
            revision = nextRev,
            idempotencyKey = idempotencyKey,
            specId = specId,
            constraints = constraints,
            sourceBranch = sourceBranch,
            sourceSha = sourceSha,
            originDevice = originDevice,
            submittedAt = Instant.now().toString,
            note = note,
            specRefs = specRefs,
            submittedBy = resolvedSubmittedBy
          )
          val updated = existing.copy(
            currentRevision = nextRev,
            revisions = existing.revisions :+ rev,
            status = ChangeStatus.Queued,
            reasonCode = "REVISED_QUEUED",
            detail = s"Revised to r$nextRev ($sourceSha); prior approval cleared",
            approvedCandidateSha = None,
            approvedPolicyVersion = None,
            approvedBy = None,
            updatedAt = Instant.now().toString
          )
          store.saveChange(updated).map(_ => updated)

  def cancelChange(workspace: Path, changeId: String): Either[String, ChangeRequest] =
    val store = new ChangeQueueStore(workspace)
    store.getChange(changeId) match
      case None => Left(s"CHANGE_NOT_FOUND: $changeId")
      case Some(existing) =>
        if existing.status == ChangeStatus.Landing then
          Left("CONFIRMING_RESULT: landing in progress; cannot falsely cancel")
        else if existing.status == ChangeStatus.Landed then
          Left("ALREADY_LANDED: cannot cancel landed change")
        else
          val updated = existing.copy(
            status = ChangeStatus.Cancelled,
            reasonCode = "CANCELLED_BY_REQUEST",
            detail = "Cancelled before landing",
            updatedAt = Instant.now().toString
          )
          val qKey = queueKeyFor(existing.repoId, existing.targetRef)
          store.getQueue(qKey).foreach { q =>
            val nextQ = q.copy(
              pendingChangeIds = q.pendingChangeIds.filterNot(_ == changeId),
              activeChangeId = if q.activeChangeId.contains(changeId) then None else q.activeChangeId,
              activeRevision = if q.activeChangeId.contains(changeId) then None else q.activeRevision
            )
            store.saveQueue(nextQ)
          }
          store.saveChange(updated).map(_ => updated)

  def statusOf(workspace: Path, changeId: String): Option[ChangeStatusResponse] =
    val store = new ChangeQueueStore(workspace)
    store.getChange(changeId).map { ch =>
      val rev = ch.revisions.lastOption
      val actions = ch.status match
        case ChangeStatus.Queued | ChangeStatus.Validating | ChangeStatus.Ready => List("cancel", "revise")
        case ChangeStatus.NeedsRevision | ChangeStatus.Blocked => List("revise", "retry", "cancel")
        case ChangeStatus.AwaitingApproval => List("approve", "cancel", "revise")
        case ChangeStatus.Landed => List("cleanup_plan")
        case _ => Nil
      val latestAttempt = store.listAttempts(changeId).sortBy(_.recordedAt).lastOption
      val receipt = store.listReceipts().filter(_.changeId == changeId).lastOption
      val binding = store.getBinding(ch.taskId)
      val cleanupJob = store.listCleanupJobs().filter(_.changeId == changeId).lastOption
      val specId = rev.map(_.specId).getOrElse("")
      val title = rev.flatMap(_.note).map(_.trim).filter(_.nonEmpty).getOrElse(
        if specId.nonEmpty then s"$specId · ${ch.changeId}" else ch.changeId
      )
      val disabledReasons = Map(
        "bypass_gate" -> "策略禁止：不授予绕过测试的权限"
      )
      ChangeStatusResponse(
        changeId = ch.changeId,
        revision = ch.currentRevision,
        status = ch.status.value,
        reasonCode = ch.reasonCode,
        detail = ch.detail,
        targetRef = ch.targetRef,
        sourceBranch = rev.map(_.sourceBranch).getOrElse(""),
        sourceSha = rev.map(_.sourceSha).getOrElse(""),
        allowedActions = actions,
        retryable = ch.status == ChangeStatus.NeedsRevision || ch.status == ChangeStatus.Blocked,
        enqueued = ch.status != ChangeStatus.Cancelled && ch.status != ChangeStatus.Superseded,
        worktreeId = ch.worktreeId,
        taskId = ch.taskId,
        specId = specId,
        title = title,
        baseSha = latestAttempt.map(_.targetBaseSha).orElse(receipt.map(_.targetBaseSha)).orElse(binding.flatMap(_.baseSha)),
        candidateSha = latestAttempt.flatMap(_.candidateSha).orElse(receipt.map(_.candidateSha)).orElse(ch.approvedCandidateSha),
        newFailures = latestAttempt.map(_.newFailures).getOrElse(Nil),
        existingFailures = latestAttempt.map(_.existingFailures).getOrElse(Nil),
        conflictFiles = latestAttempt.map(_.conflictFiles).getOrElse(Nil),
        roundNumber = latestAttempt.map(_.roundNumber).orElse(receipt.map(_.roundNumber)),
        policyVersion = latestAttempt.map(_.policyVersion).orElse(receipt.map(_.policyVersion)).orElse(ch.approvedPolicyVersion),
        gateMode = latestAttempt.map(_.gateMode).orElse(receipt.map(_.gateMode)),
        receiptId = receipt.map(_.receiptId),
        auditId = receipt.map(_.receiptId).getOrElse(s"AUD-${ch.changeId}-r${ch.currentRevision}"),
        constraints = rev.map(_.constraints).getOrElse(Nil),
        worktreePath = binding.flatMap(_.worktreePath),
        cleanupStatus = cleanupJob.map(_.status.value),
        disabledActions = disabledReasons
      )
    }

  /**
   * SI-04 & F03: Acquire serialized round lease for the queue head.
   */
  def acquireRound(
    workspace: Path,
    repoId: String,
    targetRef: String,
    leaseDurationMs: Long,
    nowMs: Long = System.currentTimeMillis()
  ): Either[String, TargetQueue] =
    val store = new ChangeQueueStore(workspace)
    val qKey = queueKeyFor(repoId, targetRef)
    val queue = store.getQueue(qKey).getOrElse(
      TargetQueue(qKey, repoId, normalizeFullRef(targetRef), None, None, None, None, Nil)
    )
    if queue.pausedReason.isDefined then
      Left(s"QUEUE_PAUSED: ${queue.pausedReason.get}")
    else
      val leaseActive = queue.activeChangeId.isDefined && queue.leaseExpiresAtMs.exists(_ > nowMs)
      if leaseActive then
        Left(s"ROUND_ACTIVE: round=${queue.activeRound.getOrElse(0L)} change=${queue.activeChangeId.get}")
      else
        val timedOutChange = if queue.activeChangeId.isDefined && queue.leaseExpiresAtMs.exists(_ <= nowMs) then queue.activeChangeId else None
        val rotatedPending = timedOutChange match
          case Some(cid) => queue.pendingChangeIds.filterNot(_ == cid) :+ cid
          case None => queue.pendingChangeIds
        rotatedPending.headOption match
          case None => Left("QUEUE_EMPTY")
          case Some(headId) =>
            store.getChange(headId) match
              case None => Left(s"CHANGE_NOT_FOUND: $headId")
              case Some(headChange) =>
                val nextRound = queue.activeRound.getOrElse(0L) + 1L
                val updatedQueue = queue.copy(
                  activeRound = Some(nextRound),
                  activeChangeId = Some(headId),
                  activeRevision = Some(headChange.currentRevision),
                  leaseExpiresAtMs = Some(nowMs + leaseDurationMs),
                  pendingChangeIds = rotatedPending
                )
                store.saveQueue(updatedQueue).map(_ => updatedQueue)

  /**
   * F06: Spec-weakening guard + strict / no-new-red comparison in same environment.
   */
  def evaluateConstraints(
    gateMode: String,
    requiredConstraints: List[ConstraintAssertion],
    baselineEvidences: List[GateEvidence],
    candidateEvidences: List[GateEvidence],
    baselineCache: Option[BaselineCacheEntry] = None,
    expectedBaseSha: Option[String] = None,
    expectedGateVersion: Option[String] = None,
    expectedEnv: Option[String] = None,
    nowMs: Long = System.currentTimeMillis()
  ): ConstraintEvalOutcome =
    val activeRequired = requiredConstraints.filter(c => c.required && c.retiredBySpec.isEmpty)
    if activeRequired.isEmpty then
      return ConstraintEvalOutcome(
        passed = false,
        reasonCode = "EVIDENCE_INCOMPLETE",
        detail = "No active required constraints declared; cannot grant blind green"
      )

    val cacheValid = baselineCache.exists { c =>
      expectedBaseSha.forall(_ == c.targetBaseSha) &&
      expectedGateVersion.forall(_ == c.gateVersion) &&
      expectedEnv.forall(_ == c.toolchainEnv) &&
      c.expiresAtEpochMs > nowMs
    }
    val effectiveBaseline =
      if baselineEvidences.nonEmpty then baselineEvidences
      else if cacheValid then baselineCache.map(_.evidences).getOrElse(Nil)
      else Nil

    if gateMode == "no-new-red" && effectiveBaseline.isEmpty && baselineCache.isDefined && !cacheValid then
      return ConstraintEvalOutcome(
        passed = false,
        reasonCode = "EVIDENCE_INCOMPLETE",
        detail = "Baseline cache provenance invalid or expired for no-new-red evaluation"
      )

    if gateMode == "strict" then
      val specReqs = requiredConstraints.map { c =>
        SpecRegressionGate.ConstraintAssertion(
          id = c.assertionId,
          openSpecSource = c.specId,
          testSelector = c.testSelector,
          required = c.required,
          verificationMode = "automated",
          retiredBySpec = c.retiredBySpec
        )
      }
      val specBase = effectiveBaseline.map { e =>
        SpecRegressionGate.GateEvidence(e.assertionId, e.status, e.failureSignature)
      }
      val specCand = candidateEvidences.map { e =>
        SpecRegressionGate.GateEvidence(e.assertionId, e.status, e.failureSignature)
      }
      val strictOutcome = SpecRegressionGate.evaluateStrict(specReqs, specBase, specCand)
      return ConstraintEvalOutcome(
        passed = strictOutcome.passed,
        reasonCode = strictOutcome.reasonCode,
        detail = strictOutcome.detail,
        newFailures = strictOutcome.candidateFailures,
        existingFailures = strictOutcome.baselineRedFailures,
        unknownFailures = strictOutcome.unknownFailures,
        unexecutedConstraints = strictOutcome.unexecutedConstraints ++ strictOutcome.weakenedAssertions
      )

    val candById = candidateEvidences.map(e => e.assertionId -> e).toMap
    val baseById = effectiveBaseline.map(e => e.assertionId -> e).toMap

    val missingOrWeakened = activeRequired.filter { req =>
      candById.get(req.assertionId) match
        case None => true
        case Some(ev) => ev.status == "skipped" || ev.status == "missing"
    }
    if missingOrWeakened.nonEmpty then
      return ConstraintEvalOutcome(
        passed = false,
        reasonCode = "SPEC_WEAKENED",
        detail = s"Required constraint(s) missing or skipped: ${missingOrWeakened.map(_.assertionId).mkString(", ")}",
        unexecutedConstraints = missingOrWeakened.map(_.assertionId)
      )

    val unknownOrIncomplete = activeRequired.filter { req =>
      candById.get(req.assertionId).exists(ev => ev.status == "timeout" || ev.status == "parse_error")
    }
    if unknownOrIncomplete.nonEmpty then
      return ConstraintEvalOutcome(
        passed = false,
        reasonCode = "EVIDENCE_INCOMPLETE",
        detail = s"Constraint execution timed out or failed to parse: ${unknownOrIncomplete.map(_.assertionId).mkString(", ")}",
        unknownFailures = unknownOrIncomplete.map(_.assertionId)
      )

    val candFailed = activeRequired.flatMap { req =>
      candById.get(req.assertionId).filter(_.status == "failed").map(ev => req.assertionId -> ev)
    }

    if candFailed.isEmpty then
      val fixed = activeRequired.collect {
        case req if baseById.get(req.assertionId).exists(_.status == "failed") => req.assertionId
      }
      ConstraintEvalOutcome(
        passed = true,
        reasonCode = "CONSTRAINTS_PASSED",
        detail = "All required constraints passed",
        fixedFailures = fixed
      )
    else if gateMode == "strict" then
      ConstraintEvalOutcome(
        passed = false,
        reasonCode = "NEW_FAILURE",
        detail = s"Strict mode failed: ${candFailed.map(_._1).mkString(", ")}",
        newFailures = candFailed.map(_._1)
      )
    else
      // no-new-red: waive only exact same assertionId + exact same failureSignature in baseline
      val (existing, newlyRed) = candFailed.partition { case (id, candEv) =>
        baseById.get(id).exists { baseEv =>
          baseEv.status == "failed" &&
          candEv.failureSignature.isDefined &&
          baseEv.failureSignature == candEv.failureSignature
        }
      }
      if newlyRed.isEmpty then
        ConstraintEvalOutcome(
          passed = true,
          reasonCode = "NO_NEW_RED_PASSED",
          detail = s"Waived pre-existing baseline failures: ${existing.map(_._1).mkString(", ")}",
          existingFailures = existing.map(_._1)
        )
      else
        ConstraintEvalOutcome(
          passed = false,
          reasonCode = "NEW_FAILURE",
          detail = s"New or changed failures in no-new-red: ${newlyRed.map(_._1).mkString(", ")}",
          newFailures = newlyRed.map(_._1),
          existingFailures = existing.map(_._1)
        )

  /**
   * F09: Inspect git worktree list --porcelain and check whether targetRef is checked out
   * or any occupying worktree is dirty / mid-operation.
   */
  def checkTargetOccupancy(workspace: Path, targetRef: String): Either[(String, String), Unit] =
    val fullTarget = normalizeFullRef(targetRef)
    git(workspace, List("worktree", "list", "--porcelain")) match
      case Left(err) => Left(("GIT_ERROR", err))
      case Right(out) =>
        val blocks = out.split("\\r?\\n\\r?\\n").toList
        val occupied = blocks.flatMap { block =>
          val lines = block.linesIterator.toList
          val wtPath = lines.find(_.startsWith("worktree ")).map(_.stripPrefix("worktree ").trim)
          val branchRef = lines.find(_.startsWith("branch ")).map(_.stripPrefix("branch ").trim)
          for
            p <- wtPath
            b <- branchRef if b == fullTarget
          yield p
        }
        occupied.headOption match
          case Some(wtPath) =>
            Left(("TARGET_CHECKED_OUT", s"Target $fullTarget is checked out at $wtPath; live ref update blocked"))
          case None => Right(())

  def approveCandidate(
    workspace: Path,
    changeId: String,
    candidateSha: String,
    policyVersion: Int,
    approvedBy: String
  ): Either[String, ChangeRequest] =
    val store = new ChangeQueueStore(workspace)
    store.getChange(changeId) match
      case None => Left(s"CHANGE_NOT_FOUND: $changeId")
      case Some(ch) =>
        val updated = ch.copy(
          approvedCandidateSha = Some(candidateSha),
          approvedPolicyVersion = Some(policyVersion),
          approvedBy = Some(approvedBy),
          status = ChangeStatus.Ready,
          reasonCode = "APPROVED_CANDIDATE",
          detail = s"Approved candidate $candidateSha under policy v$policyVersion by $approvedBy",
          updatedAt = Instant.now().toString
        )
        store.saveChange(updated).map(_ => updated)

  /**
   * P2: Single-writer landing with round verification, target drift guard,
   * checked-out occupancy guard, durable LandIntent, and orthogonal CleanupJob.
   */
  def landCandidate(
    workspace: Path,
    changeId: String,
    expectedRound: Long,
    candidateSha: String,
    expectedBaseSha: String,
    policyVersion: Int,
    toolchainEnv: String,
    gateMode: String,
    acceptedBy: String,
    isProtectedTarget: Boolean,
    autoLandEnabled: Boolean = true,
    shadowOnly: Boolean = false,
    nowMs: Long = System.currentTimeMillis(),
    simulateCrashAfterUpdateRef: Boolean = false
  ): LandingOutcome =
    val store = new ChangeQueueStore(workspace)
    if !autoLandEnabled then
      return LandingOutcome("blocked", "AUTO_LAND_DISABLED", "Auto-landing kill-switch is active; pending intents preserved")

    store.getChange(changeId) match
      case None =>
        LandingOutcome("rejected", "CHANGE_NOT_FOUND", s"Change $changeId not found")
      case Some(ch) =>
        val qKey = queueKeyFor(ch.repoId, ch.targetRef)
        val queueOpt = store.getQueue(qKey)
        // F02/F03: Stale round / stale revision guard
        val roundValid = queueOpt.exists { q =>
          q.activeChangeId.contains(changeId) &&
          q.activeRound.contains(expectedRound) &&
          q.activeRevision.contains(ch.currentRevision) &&
          q.leaseExpiresAtMs.exists(_ > nowMs)
        }
        if !roundValid then
          return LandingOutcome("stale_rejected", "STALE_ROUND", s"Round $expectedRound or revision r${ch.currentRevision} is no longer active")

        val rev = ch.revisions.last
        // F04: Approval binding & post-approval drift check
        if isProtectedTarget then
          val approvalOk =
            ch.approvedCandidateSha.contains(candidateSha) &&
            ch.approvedPolicyVersion.contains(policyVersion)
          if !approvalOk then
            val invalidated = ch.copy(
              status = ChangeStatus.AwaitingApproval,
              reasonCode = "APPROVAL_STALE",
              detail = "Protected target requires approval bound to exact candidate SHA and policy version",
              updatedAt = Instant.now().toString
            )
            store.saveChange(invalidated)
            return LandingOutcome("awaiting_approval", "APPROVAL_STALE", invalidated.detail)

        // Verify source branch still points to S
        val currentSourceSha = git(workspace, List("rev-parse", "--verify", s"refs/heads/${rev.sourceBranch}^{commit}")).toOption
        if !currentSourceSha.contains(rev.sourceSha) then
          val drifted = ch.copy(
            status = ChangeStatus.NeedsRevision,
            reasonCode = "SOURCE_DRIFT",
            detail = s"Source branch ${rev.sourceBranch} moved from ${rev.sourceSha}",
            updatedAt = Instant.now().toString
          )
          store.saveChange(drifted)
          return LandingOutcome("needs_revision", "SOURCE_DRIFT", drifted.detail)

        // Verify target ref still at B
        val currentTargetSha = git(workspace, List("rev-parse", "--verify", s"${ch.targetRef}^{commit}")).toOption
        if !currentTargetSha.contains(expectedBaseSha) then
          val drifted = ch.copy(
            status = ChangeStatus.NeedsRevision,
            reasonCode = "TARGET_DRIFT",
            detail = s"Target ${ch.targetRef} drifted from $expectedBaseSha to ${currentTargetSha.getOrElse("missing")}; candidate $candidateSha invalidated",
            approvedCandidateSha = None,
            approvedPolicyVersion = None,
            updatedAt = Instant.now().toString
          )
          store.saveChange(drifted)
          return LandingOutcome("needs_revision", "TARGET_DRIFT", drifted.detail)

        if shadowOnly then
          return LandingOutcome("shadow_ready", "SHADOW_VERIFIED", s"Shadow-only mode: candidate $candidateSha verified for $expectedBaseSha without mutating ref", Some(candidateSha))

        // Slice 1 Spec Weakening Guard (F06): block deleted/skipped/dropped constraints before landing
        SpecRegressionGate.detectGitSpecWeakeningRange(workspace, expectedBaseSha, candidateSha) match
          case Some(weak) =>
            val blocked = ch.copy(
              status = ChangeStatus.NeedsRevision,
              reasonCode = weak.reasonCode,
              detail = weak.detail,
              updatedAt = Instant.now().toString
            )
            store.saveChange(blocked)
            return LandingOutcome("needs_revision", weak.reasonCode, weak.detail)
          case None => ()

        // SpecRefs Gate: block undeclared spec-bound test touches and retirements without OpenSpec ref
        SpecRegressionGate.validateSpecRefs(workspace, expectedBaseSha, candidateSha, rev.specRefs) match
          case Some(specErr) =>
            val blocked = ch.copy(
              status = ChangeStatus.NeedsRevision,
              reasonCode = specErr.reasonCode,
              detail = specErr.detail,
              updatedAt = Instant.now().toString
            )
            store.saveChange(blocked)
            return LandingOutcome("needs_revision", specErr.reasonCode, specErr.detail)
          case None => ()

        // F09: Checked-out target occupancy guard
        checkTargetOccupancy(workspace, ch.targetRef) match
          case Left((code, msg)) =>
            val blocked = ch.copy(
              status = ChangeStatus.Blocked,
              reasonCode = code,
              detail = msg,
              updatedAt = Instant.now().toString
            )
            store.saveChange(blocked)
            return LandingOutcome("blocked", code, msg)
          case Right(_) => ()

        // F08: OS-level single-writer lock
        store.withTargetWriterLock(qKey) {
          // Re-check inside critical section (SI-05)
          val insideTargetSha = git(workspace, List("rev-parse", "--verify", s"${ch.targetRef}^{commit}")).toOption
          if !insideTargetSha.contains(expectedBaseSha) then
            Right(LandingOutcome("needs_revision", "TARGET_DRIFT", "Target drifted before critical section"))
          else
            val nowIso = Instant.now().toString
            val intentId = s"intent-${ch.changeId}-r${ch.currentRevision}-rnd$expectedRound"
            val intent = LandIntent(
              intentId = intentId,
              changeId = ch.changeId,
              revision = ch.currentRevision,
              roundNumber = expectedRound,
              repoId = ch.repoId,
              targetRef = ch.targetRef,
              expectedBaseSha = expectedBaseSha,
              candidateSha = candidateSha,
              sourceSha = rev.sourceSha,
              sourceBranch = rev.sourceBranch,
              policyVersion = policyVersion,
              approvedCandidateSha = ch.approvedCandidateSha,
              approvedPolicyVersion = ch.approvedPolicyVersion,
              status = LandIntentStatus.Pending,
              createdAt = nowIso,
              updatedAt = nowIso
            )
            store.saveLandIntent(intent) match
              case Left(err) =>
                Right(LandingOutcome("blocked", "PERSISTENCE_FAILED", s"Failed to persist LandIntent: $err"))
              case Right(_) =>
                git(workspace, List("update-ref", ch.targetRef, candidateSha, expectedBaseSha)) match
                  case Left(err) =>
                    store.saveLandIntent(intent.copy(status = LandIntentStatus.Aborted, updatedAt = Instant.now().toString))
                    Right(LandingOutcome("needs_revision", "TARGET_DRIFT", s"Conditional update-ref failed: $err"))
                  case Right(_) =>
                    val refUpdatedIntent = intent.copy(status = LandIntentStatus.RefUpdated, updatedAt = Instant.now().toString)
                    store.saveLandIntent(refUpdatedIntent)
                    if simulateCrashAfterUpdateRef then
                      Right(LandingOutcome("crash_simulated", "CRASH_AFTER_UPDATE_REF", "Simulated crash after update-ref before receipt", Some(candidateSha)))
                    else
                      val receipt = DeliveryReceipt(
                        receiptId = s"rcpt-${UUID.randomUUID().toString.take(8)}",
                        changeId = ch.changeId,
                        revision = ch.currentRevision,
                        roundNumber = expectedRound,
                        taskId = ch.taskId,
                        worktreeId = ch.worktreeId,
                        project = ch.project,
                        repoId = ch.repoId,
                        targetRef = ch.targetRef,
                        sourceBranch = rev.sourceBranch,
                        sourceSha = rev.sourceSha,
                        targetBaseSha = expectedBaseSha,
                        candidateSha = candidateSha,
                        policyVersion = policyVersion,
                        constraintIds = rev.constraints.map(_.assertionId),
                        toolchainEnv = toolchainEnv,
                        acceptedBy = acceptedBy,
                        gateMode = gateMode,
                        gateResult = "passed",
                        recordedAt = Instant.now().toString
                      )
                      store.appendReceipt(receipt)
                      store.saveLandIntent(refUpdatedIntent.copy(status = LandIntentStatus.Reconciled, updatedAt = Instant.now().toString))
                      val landedChange = ch.copy(
                        status = ChangeStatus.Landed,
                        reasonCode = "LANDED",
                        detail = s"Landed $candidateSha onto ${ch.targetRef}",
                        updatedAt = Instant.now().toString
                      )
                      store.saveChange(landedChange)
                      queueOpt.foreach { q =>
                        store.saveQueue(q.copy(
                          activeChangeId = None,
                          activeRevision = None,
                          leaseExpiresAtMs = None,
                          pendingChangeIds = q.pendingChangeIds.filterNot(_ == ch.changeId)
                        ))
                      }
                      val wtPath = workspace.toAbsolutePath.normalize.resolve(".stand/worktrees").resolve(ch.worktreeId).toString
                      val cleanupJob = CleanupJob(
                        jobId = s"cleanup-${ch.changeId}",
                        changeId = ch.changeId,
                        worktreeId = ch.worktreeId,
                        worktreePath = wtPath,
                        branch = rev.sourceBranch,
                        expectedSourceSha = rev.sourceSha,
                        status = CleanupStatus.Pending,
                        reasonCode = "PENDING_RECLAIM",
                        detail = "Queued for orthogonal recoverable reclamation",
                        updatedAt = Instant.now().toString
                      )
                      store.saveCleanupJob(cleanupJob)
                      Right(LandingOutcome("landed", "LANDED", landedChange.detail, Some(candidateSha), receipt = Some(receipt), cleanupJob = Some(cleanupJob)))
        } match
          case Left(lockErr) => LandingOutcome("blocked", lockErr, s"Target writer lock held: $lockErr")
          case Right(outcome) => outcome

  /**
   * F07: Crash recovery — reconcile pending LandIntents before dequeuing new work.
   */
  def reconcilePendingIntents(workspace: Path): List[LandIntent] =
    val store = new ChangeQueueStore(workspace)
    val existingReceipts = store.listReceipts()
    store.listPendingLandIntents().map { intent =>
      val currentSha = git(workspace, List("rev-parse", "--verify", s"${intent.targetRef}^{commit}")).toOption
      currentSha match
        case Some(sha) if sha == intent.candidateSha =>
          val hasReceipt = existingReceipts.exists(r => r.changeId == intent.changeId && r.revision == intent.revision && r.candidateSha == intent.candidateSha)
          if !hasReceipt then
            val receipt = DeliveryReceipt(
              receiptId = s"rcpt-rec-${UUID.randomUUID().toString.take(8)}",
              changeId = intent.changeId,
              revision = intent.revision,
              roundNumber = intent.roundNumber,
              taskId = store.getChange(intent.changeId).map(_.taskId).getOrElse(""),
              worktreeId = store.getChange(intent.changeId).map(_.worktreeId).getOrElse(""),
              project = store.getChange(intent.changeId).map(_.project).getOrElse(""),
              repoId = intent.repoId,
              targetRef = intent.targetRef,
              sourceBranch = intent.sourceBranch,
              sourceSha = intent.sourceSha,
              targetBaseSha = intent.expectedBaseSha,
              candidateSha = intent.candidateSha,
              policyVersion = intent.policyVersion,
              constraintIds = store.getChange(intent.changeId).flatMap(_.revisions.lastOption).map(_.constraints.map(_.assertionId)).getOrElse(Nil),
              toolchainEnv = "recovered",
              acceptedBy = "crash-recovery",
              gateMode = "recovered",
              gateResult = "reconciled",
              recordedAt = Instant.now().toString
            )
            store.appendReceipt(receipt)
          store.getChange(intent.changeId).foreach { ch =>
            store.saveChange(ch.copy(status = ChangeStatus.Landed, reasonCode = "RECONCILED_LANDED", detail = "Recovered receipt after crash", updatedAt = Instant.now().toString))
          }
          val reconciled = intent.copy(status = LandIntentStatus.Reconciled, updatedAt = Instant.now().toString)
          store.saveLandIntent(reconciled)
          reconciled
        case Some(sha) if sha == intent.expectedBaseSha =>
          val aborted = intent.copy(status = LandIntentStatus.Aborted, externalObservation = Some("Target still at expectedBaseSha; safe to re-queue"), updatedAt = Instant.now().toString)
          store.saveLandIntent(aborted)
          aborted
        case Some(sha) =>
          val isAncestor = git(workspace, List("merge-base", "--is-ancestor", intent.candidateSha, sha)).isRight
          if isAncestor then
            val obs = intent.copy(
              status = LandIntentStatus.Reconciled,
              externalObservation = Some(s"External fast-forward observed: $sha includes candidate ${intent.candidateSha}"),
              updatedAt = Instant.now().toString
            )
            store.saveLandIntent(obs)
            obs
          else
            val paused = intent.copy(
              status = LandIntentStatus.PausedReconcile,
              externalObservation = Some(s"Non-ancestor ref $sha (possible force-push/ABA); manual reconciliation required"),
              updatedAt = Instant.now().toString
            )
            store.saveLandIntent(paused)
            paused
        case None =>
          val paused = intent.copy(status = LandIntentStatus.PausedReconcile, externalObservation = Some("Target ref missing"), updatedAt = Instant.now().toString)
          store.saveLandIntent(paused)
          paused
    }

  /**
   * SI-08 & F10: Dry-run cleanup plan (read-only; never deletes anything).
   */
  def planCleanup(workspace: Path, repoId: String): CleanupPlan =
    val root = workspace.toAbsolutePath.normalize
    val regDir = root.resolve(".stand/registry")
    val wtBase = root.resolve(".stand/worktrees")
    val wtEntries = if Files.isDirectory(regDir) then
      val stream = Files.list(regDir)
      try
        stream.toArray
          .map(_.asInstanceOf[Path])
          .filter(p => p.getFileName.toString.endsWith(".json"))
          .flatMap { path =>
            Try(Files.readString(path, StandardCharsets.UTF_8)).toOption.flatMap(s => decode[Json](s).toOption).flatMap(_.asObject).map { obj =>
              val wtId = obj("wt").flatMap(_.asString).getOrElse(path.getFileName.toString.stripSuffix(".json"))
              val branch = obj("branch").flatMap(_.asString)
              val pinned = obj("pin").flatMap(_.asBoolean).getOrElse(false) || obj("pin_status").flatMap(_.asString).contains("approved")
              val mergeCommit = obj("merge_commit").flatMap(_.asString).exists(_.nonEmpty)
              val wtPath = wtBase.resolve(wtId)
              val exists = Files.isDirectory(wtPath)
              val dirty = exists && git(wtPath, List("status", "--porcelain")).toOption.exists(_.nonEmpty)
              val inOp =
                if !exists then None
                else
                  val gitDir = git(wtPath, List("rev-parse", "--git-dir")).toOption.map(d => wtPath.resolve(d))
                  gitDir.flatMap { gd =>
                    if Files.exists(gd.resolve("MERGE_HEAD")) then Some("MERGE_HEAD")
                    else if Files.isDirectory(gd.resolve("rebase-merge")) || Files.isDirectory(gd.resolve("rebase-apply")) then Some("REBASE")
                    else if Files.exists(gd.resolve("CHERRY_PICK_HEAD")) then Some("CHERRY_PICK")
                    else None
                  }
              val headSha = if exists then git(wtPath, List("rev-parse", "HEAD")).toOption else None
              val (eligible, code, detail) =
                if !exists then (false, "WORKTREE_MISSING", "Worktree directory not present on disk")
                else if pinned then (false, "PINNED", "Worktree has approved pin retention")
                else if inOp.isDefined then (false, "IN_PROGRESS_OP", s"Active git operation: ${inOp.get}")
                else if dirty then (false, "DIRTY_WORKTREE", "Worktree has uncommitted changes")
                else if !mergeCommit then (false, "UNLANDED", "Not recorded as landed in registry")
                else (true, "ELIGIBLE", "Clean, unpinned, and landed; eligible for dry-run authorized reclaim")
              CleanupPlanItem(wtId, wtPath.toString, branch, headSha, eligible, code, detail, dirty, inOp, pinned, mergeCommit)
            }
          }
          .toList
      finally stream.close()
    else Nil

    CleanupPlan(
      generatedAt = Instant.now().toString,
      repoId = repoId,
      dryRun = true,
      totalCount = wtEntries.size,
      eligibleCount = wtEntries.count(_.eligible),
      blockedCount = wtEntries.count(!_.eligible),
      items = wtEntries
    )

  /**
   * SI-08 & F10: Idempotent step-by-step reclamation with path-reuse verification.
   * Never uses `worktree remove --force` or `branch -D`.
   */
  def executeCleanup(workspace: Path, jobId: String): Either[String, CleanupJob] =
    val store = new ChangeQueueStore(workspace)
    val root = workspace.toAbsolutePath.normalize
    val managedPrefix = root.resolve(".stand/worktrees").toAbsolutePath.normalize
    store.getCleanupJob(jobId) match
      case None => Left(s"CLEANUP_JOB_NOT_FOUND: $jobId")
      case Some(job) =>
        val wtPath = Path.of(job.worktreePath).toAbsolutePath.normalize
        if !wtPath.startsWith(managedPrefix) then
          val rejected = job.copy(status = CleanupStatus.RejectedPathReuse, reasonCode = "OUTSIDE_MANAGED_ROOT", detail = s"Refused path outside .stand/worktrees: $wtPath", updatedAt = Instant.now().toString)
          store.saveCleanupJob(rejected)
          return Right(rejected)

        var current = job
        if !current.worktreeRemoved then
          if Files.isDirectory(wtPath) then
            val actualBranch = git(wtPath, List("rev-parse", "--abbrev-ref", "HEAD")).toOption
            val actualSha = git(wtPath, List("rev-parse", "HEAD")).toOption
            if !actualBranch.contains(current.branch) || !actualSha.contains(current.expectedSourceSha) then
              val rejected = current.copy(
                status = CleanupStatus.RejectedPathReuse,
                reasonCode = "REJECTED_PATH_REUSE",
                detail = s"Path $wtPath reused by branch=${actualBranch.getOrElse("?")} sha=${actualSha.getOrElse("?")}",
                updatedAt = Instant.now().toString
              )
              store.saveCleanupJob(rejected)
              return Right(rejected)
            if git(wtPath, List("status", "--porcelain")).toOption.exists(_.nonEmpty) then
              val dirty = current.copy(status = CleanupStatus.SkippedDirty, reasonCode = "DIRTY_WORKTREE", detail = "Worktree dirty; skipped", updatedAt = Instant.now().toString)
              store.saveCleanupJob(dirty)
              return Right(dirty)
            git(root, List("worktree", "remove", wtPath.toString)) match
              case Left(err) =>
                val failed = current.copy(status = CleanupStatus.FailedRetryable, reasonCode = "WORKTREE_REMOVE_FAILED", detail = err, updatedAt = Instant.now().toString)
                store.saveCleanupJob(failed)
                return Right(failed)
              case Right(_) => ()
          current = current.copy(worktreeRemoved = true, status = CleanupStatus.WorktreeRemoved, reasonCode = "WORKTREE_REMOVED", detail = "Worktree removed; pending branch delete", updatedAt = Instant.now().toString)
          store.saveCleanupJob(current)

        if !current.branchDeleted then
          val deleteResult = git(root, List("branch", "-d", current.branch)) match
            case Right(_) => Right(())
            case Left(err) =>
              val targetRefOpt = store.getChange(current.changeId).map(_.targetRef)
                .orElse(store.getBinding(current.changeId).map(_.targetLine).filter(_.nonEmpty).map(normalizeFullRef))
                .orElse(DeliveryMergeCoordinator.resolvePolicy(root, None).toOption.map(p => normalizeFullRef(p.integrationLine)))
              val isMergedToTarget = targetRefOpt.exists { tref =>
                git(root, List("merge-base", "--is-ancestor", current.expectedSourceSha, tref)).isRight
              }
              if isMergedToTarget then
                git(root, List("update-ref", "-d", s"refs/heads/${current.branch}", current.expectedSourceSha))
              else Left(err)
          deleteResult match
            case Left(err) =>
              val failed = current.copy(status = CleanupStatus.FailedRetryable, reasonCode = "BRANCH_DELETE_FAILED", detail = err, updatedAt = Instant.now().toString)
              store.saveCleanupJob(failed)
              Right(failed)
            case Right(_) =>
              val done = current.copy(branchDeleted = true, status = CleanupStatus.BranchDeleted, reasonCode = "RECLAIMED", detail = "Worktree removed and branch safely deleted", updatedAt = Instant.now().toString)
              store.saveCleanupJob(done)
              store.getChange(current.changeId).foreach(ch => releaseBinding(root, ch.taskId))
              Right(done)
        else Right(current)

  /**
   * DelegateTerminal completion hook: enqueue into ChangeAcceptanceEngine without
   * mutating any authoritative Git ref.
   */
  def submitOnDelegateCompleted(rec: DelegateRegistry.Record): Option[Either[String, SubmitAck]] =
    for
      taskId <- rec.taskId.map(_.trim).filter(_.nonEmpty)
      project <- rec.project.map(_.trim).filter(_.nonEmpty)
    yield
      val root = Path.of(rec.projectWorkspace.getOrElse(rec.cwd)).toAbsolutePath.normalize
      val store = new ChangeQueueStore(root)
      val bindingOpt = store.getBinding(taskId)
      val sourceBranchOpt = bindingOpt.map(_.sourceBranch).filter(_.nonEmpty).orElse(rec.branch.filter(_.nonEmpty))
      sourceBranchOpt match
        case None =>
          Left(s"NO_BOUND_BRANCH: task=$taskId delegate=${rec.id} has no bound source branch")
        case Some(sourceBranch) =>
          val targetLine = bindingOpt.map(_.targetLine).filter(_.nonEmpty).orElse(rec.baseBranch.filter(_.nonEmpty)).getOrElse {
            DeliveryMergeCoordinator.resolvePolicy(root, None).map(_.integrationLine).getOrElse("main")
          }
          val targetRef = normalizeFullRef(targetLine)
          val ahead = git(root, List("rev-list", "--count", s"$targetRef..refs/heads/$sourceBranch"))
            .toOption
            .flatMap(_.toIntOption)
            .getOrElse(0)
          if ahead <= 0 then
            Left(s"NO_COMMITS_AHEAD: branch=$sourceBranch has 0 commits ahead of $targetRef")
          else
            git(root, List("rev-parse", "--verify", s"refs/heads/$sourceBranch^{commit}")).flatMap { sourceSha =>
              val worktreeId = bindingOpt.map(_.worktreeId).filter(_.nonEmpty).getOrElse {
                rec.worktree.map(p => Path.of(p).getFileName.toString).getOrElse(s"task-$taskId")
              }
              val repoId = bindingOpt.map(_.repoId).filter(_.nonEmpty).getOrElse(root.toString.replace('\\', '/'))
              val originDevice = bindingOpt.map(_.originDevice).filter(_.nonEmpty).getOrElse("local")
              val delegateAddr = bindingOpt.map(_.delegate).filter(_.nonEmpty).getOrElse(s"delegate:${rec.id}")
              val specId = s"TASK-$taskId"
              val idempotencyKey = s"delegate-complete:$taskId:${rec.id}:$sourceSha"
              submitChange(
                root,
                SubmitInput(
                  repoId = repoId,
                  project = project,
                  taskId = taskId,
                  worktreeId = worktreeId,
                  originDevice = originDevice,
                  workspaceId = worktreeId,
                  targetRef = targetRef,
                  sourceBranch = sourceBranch,
                  sourceSha = sourceSha,
                  specId = specId,
                  constraints = Nil,
                  idempotencyKey = idempotencyKey,
                  note = Some(rec.title),
                  specRefs = List(SpecRef(specId, SpecRefOp.Reference)),
                  submittedBy = delegateAddr
                )
              )
            }

  /**
   * Hard Acceptance Query 1: given taskId, answer worktree / branch / baseSha / targetLine / delegate in one query.
   */
  def queryByTaskId(workspace: Path, taskId: String): Option[TaskBindingQueryResult] =
    val store = new ChangeQueueStore(workspace)
    store.getBinding(taskId).map { b =>
      val latestChange = store.listChanges().filter(_.taskId == taskId).sortBy(_.updatedAt).lastOption
      TaskBindingQueryResult(
        bindingId = b.bindingId,
        taskId = b.taskId,
        worktreeId = b.worktreeId,
        worktreePath = b.worktreePath.getOrElse(b.path),
        sourceBranch = b.branch.getOrElse(b.sourceBranch),
        baseSha = b.baseSha.getOrElse(""),
        targetLine = b.targetLine,
        delegate = b.delegate,
        state = b.state,
        policyRevision = b.policyRevision,
        changeId = latestChange.map(_.changeId),
        changeStatus = latestChange.map(_.status.value)
      )
    }

  /**
   * Hard Acceptance Query 2 (derived reverse index, no 4th store):
   * given specId, answer who touched it (delegate), which change/revision/round, and whether it landed.
   */
  def queryBySpecId(workspace: Path, specId: String): List[SpecTraceEntry] =
    val store = new ChangeQueueStore(workspace)
    val receiptsByChange = store.listReceipts().groupBy(_.changeId)
    val bindingByTask = store.listBindings().map(b => b.taskId -> b).toMap
    store.listChanges().flatMap { ch =>
      val attempts = store.listAttempts(ch.changeId)
      val receipts = receiptsByChange.getOrElse(ch.changeId, Nil)
      ch.revisions.flatMap { rev =>
        val matchedRefs = rev.specRefs.filter(_.specId == specId)
        val matched =
          if matchedRefs.nonEmpty then matchedRefs
          else if rev.specId == specId then List(SpecRef(specId, SpecRefOp.Reference))
          else Nil
        matched.map { sref =>
          val attemptForRev = attempts.filter(_.revision == rev.revision).sortBy(_.recordedAt).lastOption
          val receiptForRev = receipts.find(_.revision == rev.revision).orElse(receipts.lastOption)
          val who =
            if rev.submittedBy.nonEmpty then rev.submittedBy
            else bindingByTask.get(ch.taskId).map(_.delegate).filter(_.nonEmpty).getOrElse("")
          SpecTraceEntry(
            specId = specId,
            op = sref.op.value,
            retiredByOpenSpec = sref.retiredByOpenSpec,
            changeId = ch.changeId,
            revision = rev.revision,
            roundNumber = attemptForRev.map(_.roundNumber).orElse(receiptForRev.map(_.roundNumber)),
            submittedBy = who,
            status = ch.status.value,
            landed = ch.status == ChangeStatus.Landed,
            receiptId = receiptForRev.map(_.receiptId),
            targetRef = ch.targetRef
          )
        }
      }
    }
