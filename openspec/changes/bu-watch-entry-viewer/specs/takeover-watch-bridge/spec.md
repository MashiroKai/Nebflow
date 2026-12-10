## ADDED Requirements

### Requirement: [BWB-REQ-001] Watch tab is a read-only mode of the shared viewer

Opening `browser-watch:<agent会话id>` SHALL render the takeover viewer in watch mode: picture stage, status row (围观中, or 接管中 when `takingOver`), and 1–3x zoom pair remain. The input family (element-select, keyboard, text input, pan toggle, more-menu, finish button, element overlay) SHALL be absent from the DOM, no input forwarders attached, and the mount SHALL connect to read-only `/ws/browser-watch` (sending only `start {ticket}`).

#### Scenario: [BWB-SCN-001] Watch anatomy has no input channel

- **WHEN** the watch tab opens (static web + mocked `/ws` and `/ws/browser-watch`)
- **THEN** the pane contains the status row reading the `browserWatch.statusWatching` i18n value (zh-CN verbatim 「围观中」), the zoom pair and the picture `img`, and contains zero instances of `.takeover-select`, `.takeover-keyboard`, `textarea`, `.takeover-finish`, `.takeover-more`, `.takeover-menu`, `.takeover-elements`

#### Scenario: [BWB-SCN-002] Read-only wire and frame leg

- **WHEN** the mock `/ws/browser-watch` receives the mount's frames
- **THEN** the first outbound frame is `start` with the tab's ticket, no `input`/`elements` frames are ever sent, and a `frame` reply renders onto the picture img as a `data:image/jpeg;base64` source

### Requirement: [BWB-REQ-002] 「接入接管」bridge exists only while a request is in flight

The watch tab SHALL render the bridge button ONLY while the agent row's snapshot `browserWatch.pendingRequest` carries a correlationId; the button label renders from the `browserWatch.bridge` i18n key (zh-CN verbatim 「接入接管」), and clicking it drives the existing `browserTakeoverTicket` chain with exactly that correlationId. A snapshot without `pendingRequest` hides the bridge again.

#### Scenario: [BWB-SCN-003] Bridge presence, ticket-chain identity and re-hide

- **WHEN** a snapshot with `pendingRequest: 'req-777'` arrives, the bridge is clicked, and a follow-up snapshot without `pendingRequest` arrives
- **THEN** the bridge becomes visible with the i18n label, exactly one `browserTakeoverTicket` frame is sent whose correlationId equals `req-777`, and the bridge hides again

### Requirement: [BWB-REQ-003] Snapshot row carries the in-flight request reading

The gateway's per-row `browserWatch` projection SHALL gain `pendingRequest`: the correlationId of the oldest in-flight takeover request targeting any browser session owned by the row (in-flight = terminal empty ∧ no late replies; session match via the admission-side single-point parser), or null when none. The default stays None for legacy callers; projection read failures keep the whole block None.

#### Scenario: [BWB-SCN-004] Projection default and in-flight frame

- **WHEN** no in-flight request exists (legacy caller default) and, separately, one targeting the row's owned session exists
- **THEN** the row JSON's `pendingRequest` is null (frontend falsy contract) in the first case and equals the correlation id in the second, with the tri-state flags unchanged by the field
