## ADDED Requirements

### Requirement: [CRI-REQ-001] Author input resolves todo identifiers and message cards

Author text with a leading `#title·id` (8-hex task ID) or message card SHALL resolve before agent delivery without altering stored text. Bodies <= 4,000 UTF-16 units inject verbatim; longer ones inject 500 units plus a handle (`Schedule {action:"get", id}` or `GET /api/sessions/msg-token/<sid8-seq6>`). Snapshots, attachments, and readable local paths are bounded/marked; missing refs emit a marker and warning.

#### Scenario: [CRI-SCN-001] Short reference
- **WHEN** author input references an existing short body
- **THEN** the title and complete original body are injected to the agent

#### Scenario: [CRI-SCN-002] Long reference
- **WHEN** an existing body exceeds 4,000 UTF-16 code units
- **THEN** the first 500 units and a query handle are injected instead of the complete body

#### Scenario: [CRI-SCN-003] Missing identity
- **WHEN** the ID does not resolve
- **THEN** the agent receives an explicit unresolved marker and a diagnostic warning is recorded
