# System Prefix

## ADDED Requirements

### Requirement: [PREFIX-REQ-001] Build-embedded shared system prefix
At system-prompt assembly, the engine MUST prepend the UTF-8 classpath resource `seed/prompt-prefix.md` under the `--- SYSTEM PREFIX ---` marker before the agent prompt and conditional blocks. The resource is the sole build-time source. The engine MUST NOT read `prompt-prefix.md` from the data root; changing that external file has no effect. Changes to the resource require a new build, and existing cached session prompts retain their lifecycle.

#### Scenario: [PREFIX-SCN-001] Embedded prefix at assembly
- **WHEN** a system prompt is assembled
- **THEN** the marked resource content precedes the agent prompt and conditional blocks

#### Scenario: [PREFIX-SCN-002] External prefix is ignored
- **WHEN** the data root contains a different `prompt-prefix.md`
- **THEN** the assembled prompt still uses the build resource and excludes the external content

### Requirement: [PREFIX-REQ-002] Reviewable CLI template
`seed/prompt-prefix.md` MUST maintain a `## System CLI` section for the six global `stand <command>` families (`recall`, `messages`, `plugin`, `terms`, `profile`, `secrets`) with examples and safety boundaries, kept in sync with `CommandRegistry` and free of `tools/` relative paths. The template MUST contain only cross-project product guidance (no branch policies, CI gates, seed-parity checks, or `stand-branch-guard`), and the build MUST NOT install it into the live data root.

#### Scenario: [PREFIX-SCN-003] Product-wide CLI guidance reaches nodes
- **WHEN** an agent node's system prompt is assembled
- **THEN** the embedded prefix contains the six native `stand <command>` families in `## System CLI` and universality rule, with zero `tools/` references and without branch-guard
