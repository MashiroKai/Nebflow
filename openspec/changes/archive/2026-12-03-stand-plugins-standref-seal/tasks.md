# Tasks

- [x] Engine scan: standref sidecar resolution, shadow rule, explicit rejections, signature extension, protocol marker (`PluginRegistry`).
- [x] CLI: marker negotiation, pointer install / replace / migration / rollback, atomic sidecar flip with bounded reader-contention retry, best-effort shadow move, GC keep-3 protect-current, audit + list mirror (`tools/stand-plugins`).
- [x] CLI fixture suite `tests/stand_plugins_standref_test.py` (13 tests: negotiation fallback, fresh/replacement/migration, rollback + legacy-backup fallback + explicit failure, dangling + stem-mismatch rejection, GC, audit, occupied swap, atomic flips under concurrent readers).
- [x] Engine specs `PluginStandrefSpec` (10) + `PluginRegistrySpec` regression (18) green.
- [x] Real-engine isolated rehearsal: branch assembly, loopback ≠ 6138, synthetic responder — baseline/migration injection shapes, race batch (installs × spawns, zero refusals), crash batch (10× SIGKILL coherent), occupied swap, rollback.
- [ ] Author review and landing; production cutover scheduling (engine deployment decision) stays with the author — this branch only ships the supported mechanism.
