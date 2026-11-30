# Stand-plugins standref seal remediation (proposed)

## Intent

Close the three follow-up findings from the independent re-verification of
`bug/plugins-standref-cutover-seal` (#3480, report 2026-11-30 02:35+08) with the
lowest-risk plan the author ordered: **automatic deletion of old version trees is
withdrawn entirely**; deletion survives only in an explicit maintenance path gated by
per-tree exclusive evidence. Fixed grace seconds cannot prove an in-flight path can
still read (the reader window lives on the engine's clock and the CLI has no
cross-process handshake with the engine read side), and neither does rename-first —
so the irreversible action leaves the automatic path altogether, not merely gets a
bigger margin. Rollback no longer discards everything because the newest candidate is
invalid: candidates are validated one by one, newest first, and the first valid one is
flipped in atomically. And the downgrade path — running an old jar against a data root
that still carries the write-only, freshness-less protocol marker — is upgraded from a
manually discovered two-step procedure into the supported `recover-legacy` command plus
a contract line in every pointer-mode rollback.

Engine (`PluginRegistry.scala`) is untouched: the shadow rule, explicit rejections and
marker negotiation stay byte-identical (first-migration old/new full visibility — the
re-verified F1 property — is preserved by construction; recovery *demotes*, it never
deletes migration evidence).

## Scenarios and boundaries

- GC demotes, never deletes: a tree beyond keep-3 whose retirement clock (retirement
  ledger, written before every flip) exceeds the grace period is atomically renamed
  under a trash prefix — out of every resolution surface — and stays complete on disk.
  Ledger-less trees (pre-remediation stock, half-written crash residue) fall back to
  the creation-age rule. Rename failure (Windows open handles) is a lossless skip.
- Deletion only via `purge`: explicit maintenance command; per tree — already demoted
  (outside all surfaces), never the current pointer target (re-checked under the CLI
  lock), and a defensive rename-probe (`.purge` suffix) that skips occupied trees
  instead of partially deleting them. `--dry-run` lists without writing.
- Rollback candidate loop: newest-first candidates (non-current version leaves, then
  migration backups) are fully validated one by one; invalid newer candidates are named
  on stderr and skipped; no valid candidate means an explicit nonzero exit with the
  pointer untouched. The flip itself remains the validated-then-atomic pattern.
- `recover-legacy` (run BEFORE starting an old jar): source priority — in-place real
  dir remnant (it *is* the pre-pointer state) → newest valid migration backup → pointer
  target leaf; materialize the real dir while the sidecar still shadows it, then unlink
  the sidecar as the single visible change. Checks all run before any visible change;
  failure direction is refusal. Version trees, backups and remnants are never deleted.
  The protocol marker may remain: with no sidecar present, the CLI's legacy listing and
  a legacy engine's view agree.

## Out of scope

Engine-side marker freshness signals (would require sbt-verified Scala changes;
Beta window owns sbt), attack probes, production contact, installs into feat/base.
