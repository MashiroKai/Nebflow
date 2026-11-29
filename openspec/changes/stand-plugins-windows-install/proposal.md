# Stand-plugins Windows support (proposed)

## Intent

Unblock Windows-hosted plugin upgrades (#3459): the CLI currently crashes at import on Windows (`fcntl` is imported unconditionally), so no supported Windows installation or rollback path exists today — not even the read-only discovery commands start. POSIX behavior is unchanged. Windows gets an explicit, auditable, exclusive-window mutation path instead of a crash or an undocumented fallback; the two mechanisms are always named so a reader knows which one ran.

This change deliberately adds a new requirement ([PLUGIN-SELFSERVE-REQ-003]) to the `plugin-selfserve-cli` capability instead of modifying the active [PLUGIN-SELFSERVE-REQ-002]: the existing requirement and its scenarios stay untouched, and the Windows/audit semantics arrive as additive intent. The design rationale of the earlier change ("unsupported exchanges fail rather than using a non-atomic two-rename fallback") is superseded for Windows only, as recorded in this change's design.

## Scenarios and boundaries

- Every command starts on Windows: the writer lock uses `msvcrt.locking` (bounded wait, then the second writer is refused) instead of `fcntl.flock`; `list`/`search`/`mounts` stay read-only.
- The swap mechanism is named in dry-run previews, run output, and the audit record: macOS/Linux keep the single atomic directory exchange; Windows uses a two-rename exclusive window (the destination is briefly absent; content is never partial). The deviation from the old fail-rather-than-fallback rule is explicit, not silent.
- Before the window opens, the destination is copied to a timestamped backup. Destination occupation (an open handle below the destination) fails the first rename, so the command refuses before any visible change. If the second rename fails, the previous tree is renamed back in place. If even the restore fails, the previous tree is preserved under the stage directory and the error names its exact path; nothing is silently half-installed.
- Every real mutation attempt that passes pre-validation — success, refusal, or failure — appends one JSON line to `plugins-backups/.install-audit.jsonl`. Dry-run and pre-validation rejections still write nothing (a rejected package must not create the data root).
- Windows NTFS junctions inside a package are rejected beside symlinks.
- `--root` isolation, dry-run zero writes, backup/rollback semantics, and the activation boundary (engine rescans on its next registry read; no forced reload, no engine change, no restart) are unchanged.

## Acceptance

On Windows: `python tests/stand_plugins_install_test.py` (mechanism naming, audit, occupation/lock/junction/restore evidence) and `python tests/stand_plugins_cli_test.py` (read-only regressions), both against disposable roots. On POSIX the same install suite must keep the atomic semantics. Live upgrade rehearsal uses a disposable data root only — never the live plugin directory.
