## ADDED Requirements

### Requirement: [CAE-REQ-001] File-bound edit proposals
A Canvas Ask session SHALL propose edits only to its bound absolute text file. Edits and rewrites SHALL use a snapshot baseline, reject traversal and symlinks, and SHALL NOT create, delete, or move files. Proposals SHALL stay pending in memory until accepted or rejected. Accept SHALL write only if the snapshot is current and reload Canvas; reject SHALL leave the file unchanged. The diff card SHALL show the path and added/removed lines.

#### Scenario: [CAE-SCN-001] Proposal, acceptance and rejection
- **WHEN** a file-bound Ask proposes an in-scope text edit
- **THEN** the file remains unchanged until its card is accepted, and rejection leaves it unchanged.

#### Scenario: [CAE-SCN-002] Out of scope or stale
- **WHEN** a proposal targets another path, a symlink, a binary file, or an outdated snapshot
- **THEN** the engine SHALL refuse with an explicit error and SHALL NOT modify the file.

### Requirement: [CAE-REQ-002] File-bound Ask shell queries
For file-bound Canvas Ask, Bash SHALL default to refusal and allow only validated read-only pipelines; shell expansion, command substitution, redirection, compound operators and unsafe arguments SHALL be refused. Git SHALL be restricted to read-only subcommands with pager disabled. Other Ask contexts retain existing behavior. Allowlist validation is best-effort enforcement (revising DSA-SCN-007 and DSA-SCN-008).

#### Scenario: [CAE-SCN-003] Refuse write primitives
- **WHEN** file-bound Ask attempts a write primitive, unsafe argument, unknown command, or unparseable input
- **THEN** the engine SHALL return an explicit refusal before local or remote execution.
