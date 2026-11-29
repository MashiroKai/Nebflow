# Stand-plugins standref pointer seal (proposed)

## Intent

Close the last production-cutover blocker for Kai Research 1.3.0 (#3475 续席): the Windows
exclusive-window two-rename swap leaves the destination absent for ~10–20ms, and during that
window a concurrent new-session spawn is explicitly refused by the engine
(`PLUGIN_NOT_FOUND` → `DELEGATE_PLUGINS_REFUSED`; measured live in the isolated-injection
batch, 2026-11-30 00:29–00:59). The CLI lock only serializes writers — the engine read side
never participates, so the window is unsealed by construction.

This change adds a second, engine-negotiated replacement path — **standref pointer mode**:
the new package is written wholly into an immutable version tree under
`plugins-versions/<name>/<stamp>-<ver>/<name>/`, then a sidecar pointer file
`plugins/<name>.standref` is atomically replaced (`os.replace`, same-volume metadata
operation). The live tree is never renamed: there is no absence window to seal, a swap can
no longer be refused by directory occupation, and a writer killed at any point leaves the
pointer naming a complete tree. The engine scan resolves sidecars to version leaves, shadows
same-named real directories, and treats dangling / unparseable / identity-mismatched
pointers as explicit named rejections — never silent skips.

Negotiation is one-directional and explicit: the ENGINE writes the protocol marker
(`<dataRoot>/.stand-plugins-protocol.json`, `standref: true`) when its scan runs; the CLI
only reads it. Without the marker — notably under the currently running production jar
(2026.11.28-beta.1, which never writes it) — the CLI stays on the legacy two-rename path
byte-for-byte, so old engines see no behavioral change at all. The seal engages when an
engine build containing this branch is deployed; no new runtime dependency is introduced
(scala/os-lib/java.io on the engine, Python stdlib on the CLI).

## Scenarios and boundaries

- Marker negotiation: absent or unparseable marker ⇒ legacy path unchanged (existing
  scenarios keep passing); present marker ⇒ pointer mode for install and for rollback of
  pointer-managed plugins. The CLI never writes the marker; the engine rewrites it when
  missing.
- Pointer swaps: the version tree is fully written and validated before the flip; the
  sidecar flip is a single atomic file replace; bounded read-side retry (50×20ms) covers
  only IO-level transient contention on the sidecar file (NTFS kernel swap window) —
  exhausted retries fail explicitly with the previous version still live. This retry never
  gates correctness of the seal: the failure direction is "install did not happen", not a
  partial state.
- Migration: the first pointer install over an existing real directory preserves it as a
  timestamped legacy backup before the flip; moving the real directory away afterwards is
  best-effort. An occupied leftover stays in place, harmless (shadowed on engine and CLI
  scans) — occupation can no longer refuse a swap.
- Rollback: newest non-current version leaf wins; without any version tree the newest
  legacy backup is installed as a new version; with no source at all the command fails
  explicitly and the pointer is untouched.
- Engine scan: sidecar ⇒ load the target leaf; same-named real directory shadowed (not a
  second candidate, no duplicate-identity fire); strict pointer-stem ↔ manifest-name
  pairing; cache signature extended with resolvable target trees so version-tree damage
  resurfaces as an explicit rejection; `plugins.removed` tombstones filter pointer plugins
  by pointer name.
- Crash safety: after a writer kill at any point, the registry stays coherent (previous or
  new complete version live); orphan version trees are inert and reclaimed by GC (newest 3
  kept, plus a 120s deletion grace so GC never races an in-flight registry scan; current
  target protected).
- Out of scope: production cutover execution, engine deployment scheduling, downgrade
  automation (returning a pointer-managed root to an old engine requires removing sidecars
  and restoring real directories from the kept backups — operational, documented, not
  automated here).

## Acceptance

- `python3 -m unittest tests.stand_plugins_standref_test tests.stand_plugins_install_test
  tests.stand_plugins_cli_test` against disposable roots on Windows (13 + 20 tests).
- `sbt "testOnly nebflow.core.plugin.PluginStandrefSpec nebflow.core.plugin.PluginRegistrySpec"`
  (10 + 18 specs) against an isolated data root.
- Real-engine rehearsal with a branch-built assembly on an isolated data root, loopback
  port ≠ 6138, synthetic LLM responder (zero external network, zero credentials): baseline
  1.1.2 injection, pointer migration → 1.3.0 injection, 6 concurrent installs × 8 delegate
  spawns with zero refusals and no observer-visible absent state, 10 SIGKILL mid-install
  with coherent registry after every kill, occupied-swap success, rollback live-again.
