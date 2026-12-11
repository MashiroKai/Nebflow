## ADDED Requirements

### Requirement: [FCBG-REQ-001] Tooling test script lint cleanliness

`scripts/tests/canvas-notify-escape-and-tier.test.mjs` SHALL pass ESLint with zero errors and keep all code-tier and canvas-notice-unify assertions passing.

#### Scenario: [FCBG-SCN-001] Tooling lint and unit test pass

- **WHEN** ESLint and `node --test` run on `scripts/tests/canvas-notify-escape-and-tier.test.mjs`
- **THEN** both exit 0 with zero unused-import errors and all assertions passing
