# Design: standref seal remediation

## R1 — GC demote-only, deletion only via `purge` (#3480 F2, blocked item)

The re-verification's own minimal fixes (retirement ledger + rename-then-delete) were
overruled on one point by the author: neither fixed seconds nor rename-first PROVE an
in-flight path can still read. Deletion is irreversible; version trees are immutable
and keeping them has no correctness cost. Therefore:

- `gc_versions` (automatic, runs inside every pointer-mode install/rollback) no longer
  calls `rmtree`. Eligible trees (beyond keep-3, retirement age > grace) are ATOMICALLY
  RENAMED to `.trash-<stamp>` — same volume, no partial state. The rename demotes the
  tree out of every resolution surface at once: `version_stamp_dirs` excludes dotted
  names, so engine-facing scan mirrors, rollback candidates and future GC eligibility
  all stop seeing it.
- Retirement ledger `plugins-versions/<name>/.retired.jsonl`: every flip appends a
  `retire` event for the PREVIOUS pointer target BEFORE flipping (crash-safe ordering:
  a phantom event on a failed flip is harmless — the current target is always
  protected). The retire event is the only available reader-window proxy clock: grace
  is measured from "stopped being the pointer target", not from creation. Trees with no
  ledger entry (stock from before this batch, or a crashed half-written stage) fall
  back to the creation-age rule. Ledger write failures degrade to a stderr warning and
  never block the swap.
- `purge <name>` is the only deletion entry point. Exclusive evidence per tree:
  (1) it is already demoted (automatic rename succeeded — the tree is outside every
  surface); (2) under the CLI lock the current pointer target is re-resolved and never
  matches; (3) before `rmtree` the tree is renamed again (`.purge` suffix) — on Windows
  an occupied tree fails the rename and is skipped whole, never partially deleted; a
  partial `rmtree` leaves the `.purge` name in place (still dotted, still outside all
  surfaces) and is named in output. Purged/skipped outcomes land in the mutation audit.
  Operators may also demote manually (rename to the trash prefix = explicit judgment);
  demoted trees stay complete on disk and can be restored by renaming back.

## R2 — rollback validates candidates one by one (#3480 F3)

`pick_pointer_rollback_source` (first non-current leaf, validate once, fail all)
becomes `pointer_rollback_candidates` (newest-first generator: non-current version
leaves, then migration backups by timestamp desc). `change_package_pointer` validates
each candidate fully; the first valid one is the source; every skipped candidate is
named on stderr with its rejection reason; zero valid candidates is an explicit refusal
with the pointer untouched. Validation completes BEFORE the flip; the flip remains
`write_sidecar_atomic` (bounded retry, old value intact on exhaustion) — the
validated-then-atomic-switch ordering the author required.

## R3 — supported recovery in the rollback contract (#3480 F4)

The protocol marker is write-only, constant, and carries no freshness signal; its
presence cannot prove the RUNNING engine supports pointer mode. Two additions:

- `recover-legacy <name>` — the command form of the isolation rehearsal's stage-8
  manual recovery. Preflight (read-only): sidecar present; source resolution with full
  package validation — real-dir remnant first (it IS the pre-pointer version and is the
  same content the migration backup holds), newest valid migration backup second,
  pointer target leaf last (fresh pointer installs without migration). Execution under
  the CLI lock with an in-lock preflight re-check: materialize the real dir while the
  sidecar still shadows it (no visible change), then `os.unlink` the sidecar as the one
  atomic visibility switch. A crash between the two steps leaves the shadowed-remnant
  state (harmless, retriable, self-healing on re-run). Nothing is deleted: version
  trees, backups and remnants all survive — first-migration old/new visibility is
  preserved verbatim. Every real run lands an audit record; dry-run writes nothing.
- Contract line printed by every successful pointer-mode rollback: the marker does not
  prove the running engine supports pointer mode; run `recover-legacy` before starting
  an old jar. The delivery doc `delivery/plugins-standref-seal/remediation.md` carries
  the formal contract text.

## What is deliberately NOT done

No engine change (marker freshness would need an sbt-verified Scala batch — Beta owns
sbt; noted as optional future hardening). No automatic deletion, no purge of undemoted
trees, no recovery of absent plugins (explicit refusal), no attack probes. The CLI
lock stays a writer mutex (external writers and the engine read side do not
participate — unchanged semantics, honestly documented rather than overstated).
