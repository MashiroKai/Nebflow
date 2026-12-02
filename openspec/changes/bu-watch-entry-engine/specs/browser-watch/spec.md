## ADDED Requirements

### Requirement: [BWE-REQ-001] Single-pump multi-subscriber screencast per session

A browser session SHALL run at most ONE `Page.screencast` pump regardless of how many connections (takeover or watch) subscribe; every frame SHALL fan out to all subscribers, and each frame SHALL be Acked exactly once by the pump (never double-Acked). The last unsubscribe SHALL stop the pump (`Page.stopScreencast` + page unsubscribe); a failed pump SHALL be terminal for all subscribers and replaced on the next subscribe.

#### Scenario: [BWE-SCN-001] Two subscribers share one pump with one Ack

- **WHEN** a takeover subscriber and a watch subscriber subscribe to the same session and one CDP frame arrives
- **THEN** exactly one `Page.startScreencast` was sent and one page subscription exists
- **AND** both subscribers each hold the frame (independent `take()`)
- **AND** exactly one `Page.screencastFrameAck` is sent for that frame id

### Requirement: [BWE-REQ-002] Takeover rides the shared pump

The takeover connection SHALL obtain its frame source from the shared hub (`BrowserFrameSource`) instead of building a private pump; failure signaling (pump failure → settler terminal settlement) SHALL behave byte-identically to the shipped direct-pump path.

#### Scenario: [BWE-SCN-002] Takeover settlement unchanged over a hub subscriber

- **WHEN** the shared pump fails while a takeover is active
- **THEN** the settler settles the takeover exactly once with the failure frame `画面流故障，接管已停止` and releases the subscriber

### Requirement: [BWE-REQ-003] Watch route is read-only with takeover-identical gates

`GET /ws/browser-watch` SHALL reject the handshake unless owner anchor + trusted Origin pass (the shipped takeover gates, zero change to #3204). The route SHALL have no input/elements branches: `input` and `elements` messages SHALL be answered with an explicit error status. `start` SHALL consume a one-shot 120 s in-memory watch ticket whose consume predicate re-checks ownership (`isOwned`); a failed predicate SHALL NOT consume the ticket.

#### Scenario: [BWE-SCN-003] Input is refused and bad tickets rejected

- **WHEN** an authorized watch connection sends `start` with an unknown ticket, then `input`, then `elements`
- **THEN** the first reply is status error `围观票无效或已过期`
- **AND** each of the other two replies is status error `围观连接不接受输入；如需操作请走接管`

### Requirement: [BWE-REQ-004] Ownership gates shared with takeover

`isOwned` SHALL read only the registration slot (never the lease — watch holds no lease and never blocks verbs). `sessionsOwnedBy` SHALL enumerate browser sessions registered to an agent session; registration/removal semantics SHALL stay exactly as shipped (browser open registers; close/restart clears).

#### Scenario: [BWE-SCN-004] Lease state never leaks into the watch projection

- **WHEN** a session has an active takeover lease and another has only a registration
- **THEN** `isOwned` is true for both and `sessionsOwnedBy` lists both, while lease checks remain takeover-only

### Requirement: [BWE-REQ-005] Engine-projected `browserWatch` row block

Snapshot rows SHALL carry `browserWatch {available, session, takingOver}` projected by the engine with zero frontend derivation: `available` = browser-use mount record on the row (delegate registry `plugins`), `session` = a live browser session owned by the row, `takingOver` = live session with a takeover lease. The three flags SHALL be independent (never derived from each other); projection failure SHALL degrade to all-false without failing the snapshot.

#### Scenario: [BWE-SCN-005] Tri-state projection is honest and independent

- **WHEN** a row is mounted with one dead owned session and one live session under takeover
- **THEN** the row frames `{available: true, session: true, takingOver: true}`
- **AND** a mounted row with no owned session frames `{available: true, session: false, takingOver: false}` (disabled-button caliber)
