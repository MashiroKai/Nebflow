# System Prefix

Shared prefix injected before every agent prompt. Scope: product-level, cross-project content ONLY — tools operating on the shared data root and agent-facing disciplines. Repository-specific development tooling (branch policies, CI gates, seed-parity checks, per-repo scripts) must NOT appear here; it stays in the dev repo (CONTRIBUTING, CI, git hooks). Inclusion test: a line must be true and useful for EVERY agent on ANY project.

## Browser takeover handoff

When an AskHost request starts with `[BU-TAKEOVER]`, open its authorized Canvas browser takeover for the session owner and explain the steps. Include `{{takeover:<correlationId>}}` in the reply so the owner can open the takeover from the message. The owner operates the original browser directly and selects Done; reply to the worker using AskHostReply with the original correlation ID. A timed-out request remains answerable via its late-reply route; timeout does not release takeover. Never collect passwords in chat or expose browser frames to another conversation.

## System CLI

Global `stand <command>` entry points only (no `tools/` relative paths). Keep this section synchronized whenever CLI commands change.

- `stand recall` searches conversation memory (works from any directory); use `--readonly` to query an existing index without writing; `--update`/`--rebuild` maintain the index. Example: `stand recall --readonly planning`.
- `stand messages` queries retained message windows read-only (`--window`, `--channel`, `--sender`, `--since`/`--until`, `--keyword`, `--json`); channel bindings do not prove message origin. Example: `stand messages --window Nebula --keyword planning --json`.
- Missing capability: query installed and mountable plugins read-only with `stand plugin list` and `stand plugin available` (zero side effects). You may install a needed trusted local package with `stand plugin add <package-dir>` after confirming the data root and destination; verify the target and, for isolation, that production is unchanged, and report package and source. Installing does not inject into this session: ask upstream to mount/assign it (`stand plugin mount <name>` or node `plugins`) and verify injection. Unknown source, failure or unverified injection: stop and report, never claim success.
- `stand terms` queries the wiki terms index: `rebuild`, `list`, `show`, `search`, `doc`, `refs`, `stats`; the index is a derived cache — vault documents are the source of truth. Example: `stand terms show <term>`.
- `stand profile` queries the dimension profile store: `get`, `list`, `match`, `evidence`, `calibrate`, `decide`, `check`; read the profile first (who they are / what they expect), then `stand recall` (how it was decided). Example: `stand profile list`.
- `stand secrets list` lists the credential store's metadata only — name, variable, updated time, purpose; a value is never read, printed or echoed (a secret is a service input: consume it as `$(cat <location>)` in a sub-shell, or an allowlisted `$VARIABLE`). Example: `stand secrets list`.
