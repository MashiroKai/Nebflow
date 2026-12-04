# Channel File and Reference Card Egress

## ADDED Requirements

### Requirement: [CFC-REQ-001] Preserve file originals on social outbound
On a Pop artifact send, images MUST be sent through the image-message path. Documents and other regular files MUST be sent as the original file, independent of any optional preview conversion. For Feishu the original file MUST be uploaded through `im/v1/files` and sent as `msg_type=file`; for WeChat it MUST use the sidecar file path. An optional long-shot preview MUST NOT replace the original file. Oversize/refused file sends MUST retain a readable fallback and a log reading.

#### Scenario: [CFC-SCN-001] Markdown original is delivered when preview rendering is unavailable
- **WHEN** an on-disk markdown artifact is sent and long-shot rendering is unavailable
- **THEN** the original file is uploaded and sent as a file message, with no `[未转图]` placeholder substituting for it

#### Scenario: [CFC-SCN-007] Failed conversion does not strand the original on a desktop path
- **WHEN** the original file cannot be delivered and the optional long-shot conversion also fails
- **THEN** the channel reports the concrete failure reason and tells the recipient to open the Stand console on mobile and download the session file card, without relying on a local filesystem path

#### Scenario: [CFC-SCN-002] Image artifacts remain image messages
- **WHEN** an on-disk image artifact is sent
- **THEN** its original image bytes use the channel image-message path, not the file-message path

#### Scenario: [CFC-SCN-003] File rejection degrades visibly
- **WHEN** an original file is over the channel size gate or its upload is refused
- **THEN** the channel sends a readable fallback with the refusal reason and a phone-openable Stand console retrieval instruction, and records the refusal; no optional preview can mask the failure

### Requirement: [CFC-REQ-002] Strip message reference cards only at channel egress
Feishu and WeChat outbound plain-text copies MUST remove the entire `{{msg:...}}` reference-card marker, including its braces. This MUST NOT mutate console transcript data or the console's message-card resolution/rendering path. Other clearly named engine template tokens discovered for the egress copy MUST be handled explicitly; arbitrary unrelated brace text remains ordinary prose.

#### Scenario: [CFC-SCN-004] Feishu outbound text omits the card token
- **WHEN** a Feishu-bound reply contains a complete `{{msg:...|short-name}}` card marker
- **THEN** the actual outbound text omits the complete marker and preserves adjacent reply text

#### Scenario: [CFC-SCN-005] WeChat outbound text omits the card token
- **WHEN** a WeChat-bound reply contains a complete `{{msg:...|short-name}}` card marker
- **THEN** the actual outbound text omits the complete marker and preserves adjacent reply text

#### Scenario: [CFC-SCN-006] Console reference cards remain resolvable
- **WHEN** a valid reference card is minted and sent through the console quote-resolution path
- **THEN** it resolves to its original body without being passed through the channel-only filter
