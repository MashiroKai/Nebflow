# Stand-plugins standref reader retention (proposed)

## Intent

Close the last open gap on remediation candidate `a6c89d494` (#3486 follow-up).
The remediation batch still **moved** old paths: automatic GC renamed retired
version trees under a trash prefix during every pointer-mode switch, first
migration renamed the legacy real directory to `.shadowed-*`, and `purge`
deleted demoted trees treating the CLI write lock, an in-lock current-target
recheck and a pre-delete rename probe as per-tree exclusivity evidence. None of
these proves engine-reader exclusivity: the reader window (resolve old path →
open by that path) lives on the engine's clock and the CLI has no cross-process
handshake with the engine read side — a rename preserves bytes but still breaks
an in-flight open-by-old-path, and a rename probe only proves that no handle was
open at that instant. The original constraint therefore stands in full: without
a supported reader-lifecycle credential, old paths that may still be referenced
are neither renamed nor deleted. This continuation makes pointer-mode switch and
rollback **retirement-only** (ledger events only), keeps migrated real
directories **in place** (shadowed, retired in the ledger), and turns `purge`
into a **preview that refuses deletion** until an engine-side reader-lifecycle
credential exists.

## Scenarios and boundaries

- Retirement-only switch: `install`/`rollback` write a retire event (before the
  flip) for the tree — and for a migrated real directory — that stops being the
  resolution target, and never rename or delete anything. A reader that resolved
  an old path completes its read across any number of switch rounds, including a
  rollback round, even with every retirement clock aged past any grace period.
- Migration keeps the real directory in place (the pointer shadows it on both
  engine and CLI scans); the timestamped backup evidence **copy** remains (a
  copy is not a move); the ledger records the real directory's retirement.
  `recover-legacy` source preference naturally resolves to the in-place remnant.
- `purge` previews: names demoted `.trash-` trees (operator-renamed only — the
  automatic demotion is withdrawn) as would-purge candidates, excluding the
  current pointer target via a read-side recheck; names trees beyond keep-3 with
  their retirement provenance; then **refuses deletion** with the reason spelled
  out (CLI lock / rename probes / grace periods are not exclusivity proofs).
  Zero writes — no mutation-audit line for a preview — and `--dry-run` has the
  same shape. Demoted trees stay recoverable by renaming them back.
- The rollback candidate loop (invalid-newer-skip) and `recover-legacy` keep
  their semantics; their regression tests stay green unchanged.

## Out of scope

Engine-side reader-lifecycle credentials and protocol-marker freshness signals
(sbt-verified Scala changes; the Beta window owns sbt), disk reclamation
(deferred until the credential exists), attack probes, production contact,
installs into feat/base, merge and push.
