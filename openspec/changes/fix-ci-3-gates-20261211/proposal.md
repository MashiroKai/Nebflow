# Fix 3 failing CI gates on feat/base (run 48698888520)

## Why
CI Run `48698888520` failed on three blocking jobs: `Dropdown contract` (stale `js/chat.js:5453` exception line in `scripts/dropdown-lint-exceptions.json`), `Static quality gates` (`quality-gates-openspec-strict` using `ADDED` instead of `MODIFIED` for `QG-REQ-006`, plus OpenSpec `--strict` failures), and `Cross-platform blocking gates (Ubuntu)` (OpenSpec `--strict` failures on `plugin-registry`, `plugin-selfserve-cli`, and `stand-plugins-standref-reader-retention`).

## What Changes
- Update `scripts/dropdown-lint-exceptions.json` (`js/chat.js` line 5453 -> 5462).
- Change `openspec/changes/quality-gates-openspec-strict/specs/quality-gates/spec.md` to `## MODIFIED Requirements` for `QG-REQ-006`.
- Condense `PLUGIN-REGISTRY-REQ-001`, `PLUGIN-SELFSERVE-REQ-004`, and `PLUGIN-SELFSERVE-REQ-005` in `openspec/specs/` to <=500 chars for OpenSpec `--strict`.
- Restore omitted scenario titles `PLUGIN-SELFSERVE-SCN-014` and `PLUGIN-SELFSERVE-SCN-016` in `openspec/changes/stand-plugins-standref-reader-retention/specs/plugin-selfserve-cli/spec.md`.
- Update `scripts/check-sdd.mjs` to recognize backfilled/condensed specs originating from already-archived changes.
