## ADDED Requirements

### Requirement: [BG-REQ-001] Branch governance guards

New dev branches SHALL use `feat/*` or `bug/*` off `feat/base` (hotfix `bug/*` may derive from `main`). MR checks SHALL accept `feat/*`/`bug/*`/grandfathered `fix/*` -> `feat/base`, `main`<->`feat/base`, and `bug/*` -> `main` with an auditable `main` ancestor SHA; hotfixes need author approval. Push checks SHALL reject `main`/`release/*` updates/deletes and `feat/base` create/delete/non-FF unless overridden. Bad input fails closed; server enforces release authority.

#### Scenario: [BG-SCN-001] branch and MR checks

- **WHEN** branch and MR source names are checked
- **THEN** valid allowed names pass and invalid or unauthorized names fail.

#### Scenario: [BG-SCN-002] push destination checks

- **WHEN** Git pre-push ref records are checked
- **THEN** protected destinations fail without an explicit override, including deletion and multi-ref pushes, and malformed records fail even with an override.

### Requirement: [BG-REQ-002] Downstream release flow

The author SHALL derive every release branch — release/beta, release/stable, and any future release/* — from the promoted main only; no release branch SHALL be derived from another release branch. Release automation SHALL select the corresponding channel on those branches and SHALL NOT write changes back to main.

#### Scenario: [BG-SCN-003] Release branch routing

- **WHEN** a pipeline runs on release/beta or release/stable
- **THEN** the full GitLab pipeline and the corresponding release channel are selected, while legacy branch names do not select them.

#### Scenario: [BG-SCN-004] No upstream writeback

- **WHEN** stable release automation runs
- **THEN** it does not commit or push version changes to main.

### Requirement: [BG-REQ-003] Worktree lifecycle: one creation entry and reclamation on landing

Dev worktrees SHALL be created only via `scripts/stand-wt.py new <wtname>` at `<project>/.stand/worktrees/<wtname>/`. Once landed on `feat/base` or `main`, the worktree SHALL be removed via `git worktree remove <path>` (no `--force`), unless `git status --porcelain` is non-empty, `lsof +D <path>` is active, or `MERGE_HEAD`/`rebase-*`/`CHERRY_PICK_HEAD` exists. Branches stay; landing reports record removed, reclaimed, and skipped trees.

#### Scenario: [BG-SCN-005] One creation entry

- **WHEN** a worktree is needed for a batch
- **THEN** it is created by `scripts/stand-wt.py new` and lives under `<project>/.stand/worktrees/<wtname>/`, and a hand-written `git worktree add <arbitrary path>` is not used.

#### Scenario: [BG-SCN-006] Reclamation on landing

- **WHEN** a branch has been merged into the integration line and its worktree is clean, unheld and free of an in-flight operation
- **THEN** the landing action removes that worktree with `git worktree remove` and keeps the branch, and when a precondition fails it skips the removal, names the tree and the reason in the landing report, and never forces the deletion.

#### Scenario: [BG-SCN-007] Merged branch still holding a worktree

- **WHEN** the worktree-cleanup gate runs in a checkout that has linked worktrees
- **THEN** every worktree whose HEAD is an ancestor of `main` or `feat/base` is reported as a violation with path, branch and merge criterion and the gate exits 1, while a checkout with no judgeable worktree — a CI or hosted primary checkout, or an unavailable integration ref — passes with an explicit statement that there was nothing to judge and is never reported as either a residual or a clean claim.
