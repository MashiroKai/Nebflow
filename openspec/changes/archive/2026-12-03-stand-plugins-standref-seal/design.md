# Design — standref pointer seal

## Problem (measured, not assumed)

The isolated real-engine injection batch (2026-11-30 00:29–00:59, #3463 续席) proved:
engine read side (`PluginRegistry` mtime cache + `PluginInjection.injectedPluginBlock`)
does not participate in the CLI's `.stand-plugins.lock`; the Windows swap is a two-rename
exclusive window (`dest → stage/.replaced-<name>`, `staged → dest`) with a measured
~10–20ms absence; a spawn hitting the window is explicitly refused (`scan 6 plugin(s)`
+ `PLUGIN_NOT_FOUND`). Two minimal seal candidates existed:

1. **Bounded engine read-side retry** ("3×20ms") — rejected: the task forbids claiming a
   seal via fixed retry, and a retry papers over a structural absence instead of removing it.
2. **Engine/CLI shared critical section** (shared read lock across scan + injection) —
   viable but second-best: on POSIX `flock` (CLI) and JVM `FileLock` (fcntl record locks)
   do not interoperate, so the CLI lock flavor must change; the shared hold spans scan →
   `Plugin.md` read (long, contention-heavy); occupation refusals on the destination rename
   remain; a writer crash mid-window still leaves the destination absent.

Chosen: **versioned immutable trees + atomic pointer** (the other named candidate). It
removes the whole failure class instead of narrowing the window:

- `plugins/<name>` live trees are never renamed ⇒ no absence window, no occupation refusal
  (post-migration), no crash trap (the pointer either names the old or the new complete
  tree — `os.replace` of a regular file is a metadata-level atomic operation on same-volume
  Windows, MoveFileEx REPLACE_EXISTING).
- Rollback is a pointer flip; version trees are immutable so GC is lossy-safe: delete only
  trees beyond keep-newest-3 **and** older than a 120s grace (grace measured against the
  stamp timestamp). The grace exists because a registry rescan digests every live package
  (seconds) and, under rapid successive swaps, a pure keep-N window can delete a tree an
  in-flight scan is still walking — measured live in the isolated race batch (a digest read
  failed on a tree GC had already removed; the engine surfaced an explicit rejection that
  outlived one spawn). With the grace, GC never competes with a reader; disk cost of the
  extra retention is trivial.
- Engine read-side change is one resolution point (`PluginRegistry.snapshot`) — all
  downstream faces (injection, assets route, MCP, catalog) follow `PluginDef.dir`.

## Protocol negotiation (old-engine compatibility)

The engine writes `<dataRoot>/.stand-plugins-protocol.json`
(`{"protocol":"stand-plugins/1","standref":true}`, write-if-missing, best-effort, failure =
warn + legacy behavior). The CLI only reads it. An old jar never writes the marker ⇒ CLI
stays on the legacy two-rename path (window remains, but the failure mode is the already
proven explicit rejection — non-silent, no corruption). This makes the mixed-version state
explicable: seal engages exactly when an engine containing this branch is running, never by
guessing. A torn/partial marker read parses as not-true ⇒ legacy ⇒ safe direction.

## Engine scan semantics

- Candidates: real dirs (existing rules) + `<stem>.standref` regular files (pointer
  candidates). A real dir whose stem has a sidecar is shadowed (excluded before loading —
  a migration leftover never becomes a second candidate and never fires duplicate-identity).
- Resolution: read JSON, `target` must be a safe relative subpath inside the data root;
  target must be an existing dir; `loadPlugin(target)` decides loadability; strict pairing
  `stem == manifest name` else explicit rejection. Dangling / unparseable / mismatched ⇒
  named rejections surfaced in the same `rejected` face — never silent skips.
- Cache signature: `treeSig(pluginsDir)` (contains the sidecar file ⇒ flip ⇒ rescan) plus
  `treeSig(resolvedTarget)` for each resolvable pointer (version trees live outside
  `plugins/`; dangling contributes an empty segment so target appearance/disappearance
  always changes the signature).
- Strict pairing structurally prevents duplicate identity across pointers: two pointers can
  only both claim identity X by violating pairing, which rejects both by name.

## Transient IO on the sidecar file (measured)

Concurrent flip × read loops on NTFS showed both sides can hit a microsecond kernel swap
window: `MoveFileEx` fails `WinError 5` while a reader holds the dest without
`FILE_SHARE_DELETE`, and a racing `open()` can fail `Permission denied`. Handling:

- Writer (CLI): bounded retry 50×20ms around `os.replace` only; exhaustion ⇒ explicit
  failure, tmp cleaned, previous version still live ("install did not happen"). JVM readers
  open with `FILE_SHARE_READ|WRITE|DELETE` and do not block flips (verified in the
  real-engine race batch).
- Reader (engine + CLI mirror): bounded retry 4×15ms / 4×20ms around the sidecar read only,
  covering IO-level exceptions. Content-level failures (bad JSON, missing target, mismatch)
  are deterministic and never retried; `os.replace` atomicity means a completed read never
  sees torn content.

This retry is IO-robustness, not the seal: the seal is "the pointer always names a complete
tree", which holds with zero retries.

## Version-tree layout

`plugins-versions/<name>/<UTCstamp-micros>-<safe-version>/<name>/` — the stamp parent
carries GC chronology; the leaf carries the manifest identity name so `loadPlugin`'s
dir-name≠manifest-name warning never fires. Version dirs are immutable by convention; the
CLI never writes into an existing version dir; GC never touches the current target's
ancestor.

## Engine update dependency (explicit)

The seal requires an engine build containing this branch (no new libraries; Java 21
unchanged; additive files only — protocol marker at the data root, `plugins-versions/`
tree, `*.standref` sidecars in `plugins/`; `nebflow.json` schema untouched). The running
production jar (2026.11.28-beta.1) is fully compatible in the fallback direction: with it,
the CLI behaves exactly as today. Deploying the seal engine and running the production
cutover remain author decisions.

## Downgrade note (operational, not automated)

Returning a pointer-managed root to an old engine: remove `<name>.standref`, restore the
real directory from the kept legacy backup (or re-install any version leaf). Old engines
ignore sidecars (not directories) and `plugins-versions/` (outside `plugins/`), so leftover
pointer artifacts are invisible to them.
