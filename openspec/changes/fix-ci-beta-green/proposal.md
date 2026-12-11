# Fix CI and Beta Release lint/SDD gates

## Scope
Remove the unused `readFileSync` import in `scripts/tests/canvas-notify-escape-and-tier.test.mjs` so ESLint (`tooling-lint`) passes with zero errors, while preserving all existing code-tier and canvas-notice-unify tests.
