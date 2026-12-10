## ADDED Requirements

### Requirement: [MIL-REQ-001] Case-only Memory.md navigation index with write guards
The system SHALL maintain `~/.stand/Memory.md` as a case-only navigation index (`- <trigger> -> <memory-source>`), reject direct writes containing non-case facts or summaries, and protect `Memory.md` as an authoritative file against shell-based mutations.

#### Scenario: [MIL-SCN-001] Seed and guard Memory.md against non-case writes
- **WHEN** a direct write or shell write attempts to store non-case content in `Memory.md`
- **THEN** the guard rejects or restores the file while preserving valid case-only navigation lines
