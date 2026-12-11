# Design

- `scripts/dropdown-lint-exceptions.json` tracks exact `file:line` coordinates for legacy `document.createElement('select')` sites; shifting `js/chat.js` to 5462 restores `check-dropdown.mjs` without altering runtime behavior.
- `openspec/changes/quality-gates-openspec-strict/specs/quality-gates/spec.md` must declare `## MODIFIED Requirements` because `QG-REQ-006` already existed in `openspec/specs/quality-gates/spec.md` at `main`.
- `openspec/specs/plugin-registry/spec.md` and `openspec/specs/plugin-selfserve-cli/spec.md` were backfilled from already-archived changes (`2026-12-03-stand-plugins-standref-seal*`). Condensing their requirement paragraphs to <=500 characters satisfies `openspec validate --all --strict` while `scripts/check-sdd.mjs` continues to fail closed on unbacked edits.
