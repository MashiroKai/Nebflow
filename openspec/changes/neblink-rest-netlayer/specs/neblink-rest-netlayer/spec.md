## ADDED Requirements

### Requirement: [NEBLINK-REST-REQ-001] NebLink REST direct-first failover
NebLink REST requests MUST use the direct network leg first and may fall back to the existing proxy leg only when connection establishment fails within the shared request budget.

#### Scenario: [NEBLINK-REST-SCN-001] Connection failure uses proxy leg
- **WHEN** a direct NebLink REST connection fails during connection establishment and an existing proxy is available
- **THEN** the request uses the proxy leg within the shared time budget and exposes the selected leg in diagnostics.

#### Scenario: [NEBLINK-REST-SCN-002] Non-idempotent request is not replayed
- **WHEN** a non-idempotent write request fails after a connection has been established
- **THEN** the request is not automatically replayed on another leg.
