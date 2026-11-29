# Stand-plugins Windows support design

## Startup and locking

`fcntl` is imported only off-Windows; Windows imports `msvcrt`. The writer lock (`<root>/.stand-plugins.lock`) is held to process exit: `flock LOCK_EX` on POSIX (blocking), `msvcrt.locking(LK_LOCK, 1)` on the first byte on Windows — a bounded ~10 s retry, then the second writer exits nonzero with a lock-refusal error (`refused` in the audit), never interleaved. As before, only this CLI's writers participate; external writers and engine readers are not serialized by this lock.

## Replacement semantics

POSIX is unchanged: single atomic directory exchange (`renamex_np` / `renameat2 RENAME_EXCHANGE`) or refuse; the displaced tree is discarded with the stage after success. The earlier change's design sentence "unsupported exchanges fail rather than using a non-atomic two-rename fallback" is superseded for Windows only: on Windows, which has no atomic directory swap, the named exclusive-window dance is used instead of failing (or crashing) outright, and the deviation is declared in `--dry-run`, run output, and the audit record. The normative intent arrives as the additive [PLUGIN-SELFSERVE-REQ-003]; [PLUGIN-SELFSERVE-REQ-002] and its scenarios remain untouched.

Windows dance, entered only after the timestamped backup copy exists: (1) `rename(dest → stage/.replaced-<name>)` — occupation (an open handle below the destination) fails here, refusing before any visible change; (2) `rename(staged → dest)` — each rename is atomic, so a concurrent reader sees full old, full new, or, for the brief window, absence; (3) if step 2 fails, `rename(old → dest)` restores the previous tree in place; (4) if the restore also fails, the previous tree stays in the stage directory, the error carries its exact path (attribute `preserve`), the command exits nonzero, and the stage is deliberately not cleaned (a loud evidence line is printed instead). All staging lives under the selected root, so every rename stays on one volume.

## Audit

`plugins-backups/.install-audit.jsonl` receives one JSON line per real mutation attempt: `at`, `cmd`, `name`, `outcome` (`ok` / `refused` / `failed`), `mode` (mechanism, `null` before the mechanism was chosen), `backup` (path when one was taken), `detail` (truncated error). It is written only past pre-validation, so a rejected package never creates the data root. An audit write failure degrades to a stderr warning without flipping an already-determined result. `plugins-backups` stays invisible to the registry scan, and the audit file name does not match the rollback backup glob.

## Package screening

`validate_package` additionally rejects NTFS junctions (`os.path.isjunction` where the interpreter exposes it) beside symlinks and special files; on POSIX the extra check is inert. This closes the Windows-specific hole where a junction would be walked into and copied past the package boundary.

## Activation boundary

Unchanged from plugin-selfserve-cli: the engine registry rescans on its next read; this CLI does not call a forced-reload endpoint, alter dispatch grants, or restart anything. New-session injection is claimed only by that engine mechanism; this change does not verify a running engine and authorizes no production cutover.
