## ADDED Requirements

### Requirement: [RV-REQ-001] Limit the root user-visible face

Root session messages SHALL expose only report block bodies on user-facing surfaces. Non-root session messages SHALL retain their existing presentation, except that the `<report>` and `</report>` markers SHALL never reach a social channel's text — the channel face removes those two markers and keeps every other byte. Outside content SHALL be available in the existing turn badge.

#### Scenario: [RV-SCN-001] Extract root report bodies

- **WHEN** a root message contains multiple report blocks and outside text
- **THEN** only trimmed block bodies are selected for user-facing text
- **AND** outside text remains available on the folded process face

### Requirement: [RV-REQ-002] Separate child progress from final results

Child intermediate report blocks SHALL use a nonterminal parent progress channel. Final messages SHALL be delivered in full only by the existing result channel.

#### Scenario: [RV-SCN-002] Exclude final report from progress

- **WHEN** a child message is final
- **THEN** its report block is not separately delivered on the progress channel

### Requirement: [RV-REQ-003] Retire the output block kill switch

The `outputBlock.enabled` switch, its shared reader and its web flag SHALL be removed rather than defaulted. Prompt discipline surfaces SHALL inject without consulting any configuration so that no configuration state can produce a full-text fallback.

#### Scenario: [RV-SCN-003] A retired key cannot change any face

- **WHEN** any configuration value is written under `outputBlock.enabled`
- **THEN** the root prompt, the temp section, the ask prompts, the delegate brief, the node footnote, the subagent wrapper and the channel verdict are byte-identical to the no-configuration case
- **AND** the report discipline line is still present on every user-visible face (root, temp, ask)

### Requirement: [RV-REQ-004] Inject the discipline by visibility tier

The report discipline SHALL be injected exactly on the sessions a user reads: the root session, temp sessions and the ask prompts. Every injection site SHALL quote the single catalog constant (`Defaults.OutputBlockRule`) verbatim, and a session SHALL receive it at most once. Background agents (delegate, chain node, subagent) SHALL NOT receive it in their first message or footnote — their output is a handoff, and handoffs stay complete and unfiltered.

#### Scenario: [RV-SCN-004] Background faces carry no discipline text

- **WHEN** the delegate brief, a node protocol footnote or a subagent first message is assembled
- **THEN** it contains no report discipline line
- **AND** its layout around the removed line is otherwise unchanged
- **AND** the root section, the temp section and both ask prompts still carry the constant verbatim

#### Scenario: [RV-SCN-005] Temp and ask faces expose no raw markers

- **WHEN** a temp or ask reply contains a balanced report block
- **THEN** the visible bubble renders only the block bodies
- **AND** no `<report>` or `</report>` marker is visible in the transcript

### Requirement: [RV-REQ-005] Display background process output in full

Child progress SHALL NOT be limited to report block bodies. When a child message carries no balanced report block, the progress channel SHALL carry the whole trimmed message text; an empty balanced pair SHALL still carry nothing; markers SHALL never reach the user-visible progress face.

#### Scenario: [RV-SCN-006] Plain-text child progress is displayed

- **WHEN** a nonterminal child message carries no report block
- **THEN** the progress event carries the full trimmed text
- **AND** a child message with only an empty report pair still produces no progress event
