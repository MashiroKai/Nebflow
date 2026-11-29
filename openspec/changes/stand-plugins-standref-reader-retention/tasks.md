# Tasks

- [x] CLI switch/rollback retirement-only: `gc_versions` demotion engine removed from the codebase; retire-ledger events only (previous stamp tree + migrated real directory), written before every flip (`tools/stand-plugins`).
- [x] CLI migration keeps the legacy real directory in place: `.shadowed-*` move withdrawn, backup evidence copy retained, real-dir retirement recorded in the ledger.
- [x] CLI `purge` downgraded to preview + refusal: names would-purge candidates (demoted trees, current target excluded via read-side recheck) and beyond-keep trees with retirement provenance; zero writes, no audit line, `--dry-run` same shape; recovery-by-renaming-back documented.
- [x] Test suite `tests/stand_plugins_standref_test.py` rewritten for the constraint (reader-resolved-path completion across switch rounds; switch rounds keep all trees; purge previews and refuses; migration keeps real dir in place; recover-legacy prefers in-place remnant); invalid-backup-skip and recover-legacy regressions kept green; install 12 + cli 8 regression green.
- [ ] Author review and landing; sbt branch gate (compile + PluginStandrefSpec regression — engine untouched) and assembly rebuild stay in the Beta window's exclusive slot; engine-side reader-lifecycle credential (marker freshness / reader epoch) is the follow-up engine batch that would re-enable real disk reclamation.
