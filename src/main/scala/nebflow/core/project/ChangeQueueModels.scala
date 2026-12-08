package nebflow.core.project

import io.circe.*
import io.circe.generic.semiauto.*

object ChangeQueueModels:

  enum ChangeStatus(val value: String):
    case Queued extends ChangeStatus("queued")
    case Validating extends ChangeStatus("validating")
    case Ready extends ChangeStatus("ready")
    case Landing extends ChangeStatus("landing")
    case Landed extends ChangeStatus("landed")
    case NeedsRevision extends ChangeStatus("needs_revision")
    case Blocked extends ChangeStatus("blocked")
    case AwaitingApproval extends ChangeStatus("awaiting_approval")
    case Cancelled extends ChangeStatus("cancelled")
    case Superseded extends ChangeStatus("superseded")

  object ChangeStatus:
    given Encoder[ChangeStatus] = Encoder.encodeString.contramap(_.value)
    given Decoder[ChangeStatus] = Decoder.decodeString.emap { s =>
      ChangeStatus.values.find(_.value == s).toRight(s"unknown ChangeStatus: $s")
    }

  enum LandIntentStatus(val value: String):
    case Pending extends LandIntentStatus("pending")
    case RefUpdated extends LandIntentStatus("ref_updated")
    case ReceiptWritten extends LandIntentStatus("receipt_written")
    case Reconciled extends LandIntentStatus("reconciled")
    case PausedReconcile extends LandIntentStatus("paused_reconcile")
    case Aborted extends LandIntentStatus("aborted")

  object LandIntentStatus:
    given Encoder[LandIntentStatus] = Encoder.encodeString.contramap(_.value)
    given Decoder[LandIntentStatus] = Decoder.decodeString.emap { s =>
      LandIntentStatus.values.find(_.value == s).toRight(s"unknown LandIntentStatus: $s")
    }

  enum CleanupStatus(val value: String):
    case Pending extends CleanupStatus("pending")
    case WorktreeRemoved extends CleanupStatus("worktree_removed")
    case BranchDeleted extends CleanupStatus("branch_deleted")
    case SkippedOccupied extends CleanupStatus("skipped_occupied")
    case SkippedDirty extends CleanupStatus("skipped_dirty")
    case SkippedPinned extends CleanupStatus("skipped_pinned")
    case RejectedPathReuse extends CleanupStatus("rejected_path_reuse")
    case FailedRetryable extends CleanupStatus("failed_retryable")

  object CleanupStatus:
    given Encoder[CleanupStatus] = Encoder.encodeString.contramap(_.value)
    given Decoder[CleanupStatus] = Decoder.decodeString.emap { s =>
      CleanupStatus.values.find(_.value == s).toRight(s"unknown CleanupStatus: $s")
    }

  final case class TaskBinding(
    taskId: String,
    repoId: String,
    originDevice: String,
    workspaceId: String,
    worktreePath: Option[String],
    branch: Option[String],
    baseSha: Option[String],
    lifecycle: String, // active | completed | abandoned | readonly
    owner: String,
    updatedAt: String
  )

  object TaskBinding:
    given Codec[TaskBinding] = deriveCodec

  final case class ConstraintAssertion(
    specId: String,
    assertionId: String,
    testSelector: String,
    required: Boolean = true,
    retiredBySpec: Option[String] = None
  )

  object ConstraintAssertion:
    given Codec[ConstraintAssertion] = deriveCodec

  final case class GateEvidence(
    assertionId: String,
    status: String, // passed | failed | skipped | missing | timeout | parse_error
    failureSignature: Option[String] = None
  )

  object GateEvidence:
    given Codec[GateEvidence] = deriveCodec

  final case class BaselineCacheEntry(
    targetBaseSha: String,
    gateVersion: String,
    toolchainEnv: String,
    scope: String,
    expiresAtEpochMs: Long,
    evidences: List[GateEvidence]
  )

  object BaselineCacheEntry:
    given Codec[BaselineCacheEntry] = deriveCodec

  final case class ChangeRevision(
    revision: Int,
    idempotencyKey: String,
    specId: String,
    constraints: List[ConstraintAssertion],
    sourceBranch: String,
    sourceSha: String,
    originDevice: String,
    submittedAt: String,
    note: Option[String] = None
  )

  object ChangeRevision:
    given Codec[ChangeRevision] = deriveCodec

  final case class ChangeRequest(
    changeId: String,
    repoId: String,
    targetRef: String, // full ref, e.g. refs/heads/feat/base
    taskId: String,
    worktreeId: String,
    project: String,
    currentRevision: Int,
    revisions: List[ChangeRevision],
    status: ChangeStatus,
    reasonCode: String,
    detail: String,
    approvedCandidateSha: Option[String] = None,
    approvedPolicyVersion: Option[Int] = None,
    approvedBy: Option[String] = None,
    updatedAt: String
  )

  object ChangeRequest:
    given Codec[ChangeRequest] = deriveCodec

  final case class TargetQueue(
    queueKey: String, // <repoId>::<fullTargetRef>
    repoId: String,
    targetRef: String,
    activeRound: Option[Long],
    activeChangeId: Option[String],
    activeRevision: Option[Int],
    leaseExpiresAtMs: Option[Long],
    pendingChangeIds: List[String],
    consecutiveEnvFailures: Int = 0,
    pausedReason: Option[String] = None
  )

  object TargetQueue:
    given Codec[TargetQueue] = deriveCodec

  final case class Attempt(
    attemptId: String,
    changeId: String,
    revision: Int,
    roundNumber: Long,
    sourceSha: String,
    targetBaseSha: String,
    candidateSha: Option[String],
    policyVersion: Int,
    toolchainEnv: String,
    gateMode: String, // strict | no-new-red
    outcome: String,
    reasonCode: String,
    conflictFiles: List[String] = Nil,
    newFailures: List[String] = Nil,
    existingFailures: List[String] = Nil,
    fixedFailures: List[String] = Nil,
    unknownFailures: List[String] = Nil,
    unexecutedConstraints: List[String] = Nil,
    recordedAt: String
  )

  object Attempt:
    given Codec[Attempt] = deriveCodec

  final case class LandIntent(
    intentId: String,
    changeId: String,
    revision: Int,
    roundNumber: Long,
    repoId: String,
    targetRef: String,
    expectedBaseSha: String,
    candidateSha: String,
    sourceSha: String,
    sourceBranch: String,
    policyVersion: Int,
    approvedCandidateSha: Option[String],
    approvedPolicyVersion: Option[Int],
    status: LandIntentStatus,
    externalObservation: Option[String] = None,
    createdAt: String,
    updatedAt: String
  )

  object LandIntent:
    given Codec[LandIntent] = deriveCodec

  final case class DeliveryReceipt(
    protocolVersion: Int = 1,
    receiptId: String,
    changeId: String,
    revision: Int,
    roundNumber: Long,
    taskId: String,
    worktreeId: String,
    project: String,
    repoId: String,
    targetRef: String,
    sourceBranch: String,
    sourceSha: String,
    targetBaseSha: String,
    candidateSha: String,
    policyVersion: Int,
    constraintIds: List[String],
    toolchainEnv: String,
    acceptedBy: String,
    gateMode: String,
    gateResult: String,
    recordedAt: String
  )

  object DeliveryReceipt:
    given Codec[DeliveryReceipt] = deriveCodec

  final case class CleanupJob(
    jobId: String,
    changeId: String,
    worktreeId: String,
    worktreePath: String,
    branch: String,
    expectedSourceSha: String,
    status: CleanupStatus,
    reasonCode: String,
    detail: String,
    worktreeRemoved: Boolean = false,
    branchDeleted: Boolean = false,
    updatedAt: String
  )

  object CleanupJob:
    given Codec[CleanupJob] = deriveCodec

  final case class CleanupPlanItem(
    worktreeId: String,
    worktreePath: String,
    branch: Option[String],
    headSha: Option[String],
    eligible: Boolean,
    reasonCode: String,
    detail: String,
    dirty: Boolean,
    inProgressOp: Option[String],
    pinned: Boolean,
    landed: Boolean
  )

  object CleanupPlanItem:
    given Codec[CleanupPlanItem] = deriveCodec

  final case class CleanupPlan(
    generatedAt: String,
    repoId: String,
    dryRun: Boolean,
    totalCount: Int,
    eligibleCount: Int,
    blockedCount: Int,
    items: List[CleanupPlanItem]
  )

  object CleanupPlan:
    given Codec[CleanupPlan] = deriveCodec

  final case class ChangeStatusResponse(
    protocolVersion: Int = 1,
    changeId: String,
    revision: Int,
    status: String,
    reasonCode: String,
    detail: String,
    targetRef: String,
    sourceBranch: String,
    sourceSha: String,
    allowedActions: List[String],
    retryable: Boolean,
    enqueued: Boolean,
    worktreeId: String = "",
    taskId: String = "",
    specId: String = "",
    title: String = "",
    baseSha: Option[String] = None,
    candidateSha: Option[String] = None,
    newFailures: List[String] = Nil,
    existingFailures: List[String] = Nil,
    conflictFiles: List[String] = Nil,
    roundNumber: Option[Long] = None,
    policyVersion: Option[Int] = None,
    gateMode: Option[String] = None,
    receiptId: Option[String] = None,
    auditId: String = "",
    constraints: List[ConstraintAssertion] = Nil,
    worktreePath: Option[String] = None,
    cleanupStatus: Option[String] = None,
    disabledActions: Map[String, String] = Map.empty
  )

  object ChangeStatusResponse:
    given Codec[ChangeStatusResponse] = deriveCodec
