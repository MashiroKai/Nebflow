## MODIFIED Requirements

### Requirement: [QG-REQ-006] Cross-platform compatibility static gate

Shared scripts, source files, and tests SHALL NOT introduce unguarded OS-specific paths (`/Library/Java/...`, `/Users/...`, `/tmp/...`), POSIX-only runtime APIs (`process.getuid()`, `import pwd`), raw path-separator equality checks, or silent `if (!isWindows)` test swallowing. Existing legacy hits SHALL be ratcheted down in `scripts/check-cross-platform.exemptions.json`; any new violation or stale exemption SHALL fail `node scripts/check-cross-platform.mjs`.

#### Scenario: [QG-SCN-007] Reject unguarded platform-specific patterns

- **WHEN** `node scripts/check-cross-platform.mjs` runs against a codebase or fixture containing an unexempted hardcoded macOS JDK path, bare `process.getuid()` / `import pwd`, or unguarded silent OS test skip
- **THEN** the gate exits nonzero and identifies the offending file, line, and rule ID
- **AND** guarding the code by platform, using explicit countable `assume(...)`, or removing the violation restores exit 0
