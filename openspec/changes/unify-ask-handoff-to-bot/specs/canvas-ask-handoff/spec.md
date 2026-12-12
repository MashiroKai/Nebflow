## ADDED Requirements

### Requirement: [AHB-REQ-001] Every handoff uses one channel

A handoff from any identity (Canvas Ask, GitViz ask, Bot, temp) SHALL be delivered through the single port `HandoffToBotPort.deliver`, reached only through the `HandoffToBotTool` face (`HandoffToBot` or its `SendMessage(to="bot:...")` equivalent), and no second delivery primitive, wire encoding or ack frame SHALL exist for Ask.

#### Scenario: [AHB-SCN-001] An Ask handoff reaches the target Bot session

- **WHEN** an Ask session hands a multi-file task to a named Bot
- **THEN** the request SHALL reach that Bot's session through `HandoffToBotPort` carrying the structured task title, task detail, context refs and the originating ask session as `replyTo`, and the single `handoffReceipt` frame SHALL be pushed to the originating session.

#### Scenario: [AHB-SCN-002] Handoff target selection never falls back to the default Bot

- **WHEN** a handoff names no Bot and the project binding yields zero or several Bots
- **THEN** the engine SHALL return every candidate (including the `default` Bot when unbound) as `selection_required` in the `handoffReceipt` frame, SHALL NOT deliver, and SHALL let the user's pick decide; a project bound to exactly one Bot SHALL be delivered to that Bot without a prompt.

### Requirement: [AHB-REQ-002] The Ask surface carries no handoff-specific state

The Ask face SHALL NOT expose the retired `send_message_to_main_chat` tool, an Ask binding SHALL NOT persist or read a `mainSessionId`, and the Ask panel SHALL consume only the shared `handoffReceipt` frame.

#### Scenario: [AHB-SCN-003] The Ask inventory and the binding index drop the Ask-only handoff

- **WHEN** the Ask tool face is read and an existing `index.json` containing `mainSessionId` is loaded
- **THEN** the retired tool SHALL be absent from the allowlist and the registry, and the binding SHALL load with the legacy key ignored — no migration, no error, no field rewritten.

#### Scenario: [AHB-SCN-004] The panel shows the handoff state and confirms picks idempotently

- **WHEN** a delivered or `selection_required` receipt frame arrives, and the user picks a candidate Bot
- **THEN** the panel SHALL render "already handed off to <Bot>" or the candidate chips inside the existing status row, SHALL keep the transcript free of extra bubbles, and confirming a pick SHALL call the existing idempotent select leg exactly once.

### Requirement: [AHB-REQ-003] An Ask session knows its project and its Bots

The assembled Ask context SHALL state the bound project and its Bot roster when the binding resolves to a project, and SHALL degrade to no identity section when resolution fails, so routing never depends on the model guessing.

#### Scenario: [AHB-SCN-005] The assembled prompt states project identity and the Bot roster

- **WHEN** an Ask binding resolves to a project with one or more bound Bots
- **THEN** the assembled prompt SHALL contain the project name, each bound Bot's name, id and intro, and the handoff instruction naming `HandoffToBot` / `SendMessage(to="bot:...")`.

#### Scenario: [AHB-SCN-006] An unresolvable project degrades to no identity section

- **WHEN** the project or its Bot roster cannot be resolved while assembling the prompt
- **THEN** assembly SHALL still succeed with the prompt unchanged apart from the missing identity section, and the failure SHALL be logged as a warning rather than raised.
