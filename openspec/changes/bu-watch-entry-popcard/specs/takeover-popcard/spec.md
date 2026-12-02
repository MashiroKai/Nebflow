## ADDED Requirements

### Requirement: [BWP-REQ-001] Structured takeover request card

The askhost injection carrying a `[BU-TAKEOVER]` pointer SHALL render as a structured card: header `接管请求 · <agent short name>`, a URL row (single-line ellipsis, verbatim on title) and a reason row (both omitted when their pointer lines are absent), an action button whose label renders from the `takeover.openInCanvas` i18n key (zh-CN verbatim 「在 Canvas 打开」), and a status row. Clicking the button SHALL drive the existing `browserTakeoverTicket` chain with the correlationId from the injection marker; the engine admission function SHALL keep reading only the `session:` line.

#### Scenario: [BWP-SCN-001] Card anatomy and ticket-chain identity

- **WHEN** an askhost injection with the four-line pointer body renders and the action button is clicked
- **THEN** the card shows the header, the verbatim url and reason rows and the i18n-keyed button label
- **AND** exactly one `browserTakeoverTicket` frame is sent whose correlationId equals the marker id

#### Scenario: [BWP-SCN-002] Absent display lines and non-takeover injections

- **WHEN** the pointer body lacks url/reason lines, or an askhost injection carries no `[BU-TAKEOVER]` marker
- **THEN** no url/reason rows render (header falls back to the request-id prefix) and no card renders respectively

#### Scenario: [BWP-SCN-004] Card visible under default display settings

- **WHEN** the primary-conversation injection-row display switch is at its shipped default (off)
- **THEN** the takeover request card row stays visible and its action button is clickable — the mute switch hides event chatter, never a pending, actionable request

### Requirement: [BWP-REQ-002] Status row flips on ledger truth only

The status row SHALL render 等待中 and flip to the shipped timeout sentence ONLY when the engine ledger reports the request timed out; every other state word (pending/answered/unavailable/delivered/missing) SHALL NOT flip the card. The flip source SHALL be the read-only `askhostState` query face; the engine SHALL NOT push timeout events, and polling SHALL only run while the page is visible and only while subscribers exist.

#### Scenario: [BWP-SCN-003] Timeout flip and terminal honesty

- **WHEN** the engine answers `askhostStateResult` with `timedOut` for one card and `answered` for another
- **THEN** the first card's status renders the `takeover.timedOut` i18n value (zh-CN verbatim 「该请求已超时，agent 已恢复运行」) and the second keeps 等待中
