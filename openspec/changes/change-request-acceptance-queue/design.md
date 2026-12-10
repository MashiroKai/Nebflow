# Design: Change Request, Branch Acceptance Queue, and Recoverable Reclamation

## Architecture Overview
The change acceptance pipeline separates **request submission**, **serialized candidate validation**, **single-writer ref landing**, and **recoverable reclamation** into distinct durable stages under `<workspace>/.stand/change-queue/`.

### Persistent Entities
1. `TaskBinding`: binds `(repoId, originDevice, taskId, workspaceId, worktreePath, branch, baseSha, lifecycle, owner)`. Reused across Mail/restarts; read-only tasks hold no worktree (`SI-02`).
2. `ChangeRequest` & `ChangeRevision`: immutable `(changeId, revision, idempotencyKey, specId, constraints, sourceBranch, sourceSha, targetRef, originDevice, status, reasonCode)`. Same `idempotencyKey` + identical payload returns the existing ACK; same key + different payload fails with `IDEMPOTENCY_CONFLICT`; revisions preserve prior evidence (`SI-03`).
3. `TargetQueue`: keyed by `(repoId, fullTargetRef)` (e.g., `refs/heads/feat/base`). Enforces at most one active landing round (`roundNumber`, `leaseExpiresAt`, `headChangeId`, `headRevision`) without holding Git locks or long DB transactions (`SI-04`).
4. `Attempt` & `DeliveryReceipt`: binds `(changeId, revision, roundNumber, sourceSha S, targetBaseSha B, candidateSha M, policyVersion, constraintSet, toolchainEnv, gateMode, gateResult, baselineRedSet, candidateRedSet)` (`SI-05`, `SI-06`).
5. `LandIntent`: write-ahead durable intent (`intentId, changeId, revision, roundNumber, targetRef, expectedBaseSha B, candidateSha M, approvedCandidateSha, approvedPolicyVersion, status: pending -> ref_updated -> receipt_written -> reconciled | aborted`) (`F07`).
6. `CleanupJob`: orthogonal to `landed` state (`pending -> worktree_removed -> branch_deleted | skipped_occupied | skipped_dirty | skipped_unpinned | rejected_path_reuse`) (`SI-08`, `F10`).
7. `ConstraintMapping`: maps `specId` (`GIT-HANDOFF-01`, etc.) <-> `assertionId` / `testSelector` <-> `runEvidence` <-> `changeId`.

### Key Safety Mechanisms & Trade-offs
- **OS-Level Single-Writer Lock (`F08`)**: Uses `java.nio.channels.FileChannel.tryLock()` per `(repoId, fullTargetRef)`. Process-owned by the OS; cannot be stolen by deleting a lock file.
- **Checked-Out Target Guard (`F09`)**: Before any live ref update, inspects `git worktree list --porcelain` and worktree dirtiness/`MERGE_HEAD`/`rebase-*`/`CHERRY_PICK_HEAD`. Live ref landing returns `blocked` (`TARGET_CHECKED_OUT`) whenever any worktree checks out the target ref (`feat/base`) unless running in `shadow_only` mode; with `D:/stand/stand` switched to `dev/main`, `feat/base` is un-checked-out and unblocked.
- **Target Drift & Approval Binding (`F04`, `SI-05`)**: Protected approvals bind `(candidateSha M, policyVersion)`. If `B` moves, `S` changes, or `policyVersion` changes, approval and `M` are invalidated.
- **Spec Weakening Guard (`F06`)**: In both `strict` and `no-new-red` modes, compares baseline `B` and candidate `M` in the same environment. Missing/deleted/skipped assertions without an approved OpenSpec retirement, missing gate commands, timeouts, parse errors, or ungrounded caches fail closed (`SPEC_WEAKENED` / `EVIDENCE_INCOMPLETE`).
- **Crash Recovery (`F07`)**: `reconcilePendingIntents` runs before any new dequeue: `pending` + `ref == B` retries/revalidates; `pending`/`ref_updated` + `ref == M` writes missing receipt and marks `reconciled`; external fast-forward (`M` ancestor of `ref`) records observation without forging attribution; ABA/force-push pauses reconciliation.
- **Kill-Switch (`F13`)**: Disabling `autoLandEnabled` freezes new auto-landing, reconciles pending intents, preserves source trees, and never falls back to legacy bypass paths.
- **Plugin Contract Matrix (P0)**: Reuses existing `org.nebflow/*` host extension surface (`stand-dev` 1.5.2, `visual-report` 2.0.0, `stand-plugin-creator` 2.1.0); host retains exclusive authority over identity, queue, and ref writes (`SI-01`).
