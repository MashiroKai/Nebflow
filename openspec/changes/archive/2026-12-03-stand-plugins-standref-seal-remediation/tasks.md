# Tasks

- [x] CLI GC demote-only: retirement ledger (`.retired.jsonl`, written before every flip), trash-prefix atomic rename, dotted names excluded from `version_stamp_dirs`; automatic `rmtree` withdrawn (`tools/stand-plugins`).
- [x] CLI `purge` maintenance command: demoted-only, in-lock current-target recheck, rename-probe exclusive check (occupied = skip whole), partial-delete leftovers named, `--dry-run`, audit.
- [x] CLI rollback candidate loop: `pointer_rollback_candidates` (newest-first leaves then migration backups), per-candidate full validation, skipped candidates named on stderr, explicit refusal when none valid; flip stays validated-then-atomic.
- [x] CLI `recover-legacy` command: source priority remnant → migration backup → pointer target; preflight before any visible change; in-lock re-check; shadowed materialization then single sidecar unlink; nothing deleted; contract output; `--dry-run`; audit.
- [x] Rollback contract line on successful pointer-mode rollback (marker has no freshness signal; run `recover-legacy` before an old jar).
- [x] Test suite `tests/stand_plugins_standref_test.py` extended 14 → 27 (demote/ledger clock, candidate loop, purge + occupied skip on Windows, recover-legacy matrix); install 12 + cli 8 regression green.
- [ ] Author review and landing; sbt branch gate (compile + PluginStandrefSpec regression — engine untouched) and assembly rebuild stay in the Beta window's exclusive slot.
