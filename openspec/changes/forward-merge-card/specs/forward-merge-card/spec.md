## ADDED Requirements

### Requirement: [FMC-REQ-001] A merged card is one additive social message kind

A merged card SHALL be sent as one message on the existing social send routes
(`POST /api/friends/{friendUserId}/messages`, `POST /api/groups/{groupId}/messages`) and
SHALL NOT introduce a new endpoint, port or transport. The request MUST carry the additive
optional fields `kind` (`"merge-card"`) and `mergeCard`, plus a non-blank `body` holding
the plain-text digest of every packed message. `mergeCard` MUST carry `total` and `items`,
and each item MUST carry `body`, `senderName`, `direction`, `createdAt`,
`sourceConversationId` and `sourceConversationName`. Any request without `kind` MUST
produce a byte-identical request and response to the pre-change behaviour.

#### Scenario: [FMC-SCN-001] Merged card request carries the packed message set

- **WHEN** a card of three messages is sent to a friend conversation
- **THEN** the request body carries `kind: "merge-card"`, a non-blank digest `body`, and
  a `mergeCard.items` array of three entries each with body, sender name, direction,
  time and source conversation id and name

#### Scenario: [FMC-SCN-002] A message without a kind stays byte-identical

- **WHEN** a plain text message with attachments is sent with no `kind` field
- **THEN** the request and the response carry no `kind` and no `mergeCard` key, and are
  byte-identical to the pre-change shape

#### Scenario: [FMC-SCN-003] Read path returns the card verbatim

- **WHEN** a conversation containing one card message is fetched
- **THEN** that row carries `kind` and `mergeCard` unchanged and every other row carries
  neither key

### Requirement: [FMC-REQ-002] Card validation is all-or-nothing

The server SHALL validate a card before the upstream send and MUST reject it as a whole
when `mergeCard` is missing, `items` is not an array or is empty, `items` exceeds 100
entries, an item `body` is blank, an item `body` exceeds the 4000-character clamp, or the
digest `body` is blank. A rejection MUST answer `400` with `{"error":
"MERGE_CARD_INVALID"}` and MUST store nothing.

#### Scenario: [FMC-SCN-004] A malformed card is refused and nothing is stored

- **WHEN** a request carries `kind: "merge-card"` with an empty `items` array, or an item
  whose `body` is blank, or an item `body` of 4001 characters
- **THEN** the response is `400` with error `MERGE_CARD_INVALID` and the conversation gains
  no row

#### Scenario: [FMC-SCN-005] A blank digest is refused

- **WHEN** a request carries `kind: "merge-card"`, a valid non-empty `items` array and a
  blank `body`
- **THEN** the response is `400` with error `MERGE_CARD_INVALID`, because `body` is the
  card's fallback rendering and cannot be empty

### Requirement: [FMC-REQ-003] Thumbnail card face and detail layer

The receiving client SHALL render a card message as a thumbnail card in the message
bubble, carrying the localized title, a count badge stating the packed message count, and
the leading digest lines, and MUST provide a detail layer listing every packed message
with its sender, direction, body, time and source conversation label. The client MUST NOT
infer any field the payload does not carry: a missing source conversation name renders as
unknown rather than as the current conversation.

#### Scenario: [FMC-SCN-006] Card message renders the thumbnail face

- **WHEN** a message row carrying `kind: "merge-card"` is rendered in the flow
- **THEN** the bubble shows the localized card title, a badge with the packed count, and
  the leading digest lines, and no raw i18n key appears

#### Scenario: [FMC-SCN-007] Detail layer lists every packed message

- **WHEN** the card face is activated on either platform
- **THEN** the detail layer lists every packed entry in packed order with sender,
  direction, body, time and source conversation label, scrolls inside the layer, and
  opens as a full-screen sheet on the mobile layer

### Requirement: [FMC-REQ-004] The merge mode switch produces exactly one send

`planForward` with `FORWARD_MODE_MERGE` and a friend or group target SHALL produce one
plan whose execution is exactly one REST send carrying the note as its own leading message
plus the card. The planner MUST refuse a merge with fewer than two forwardable sources
(`merge-too-few`) before any send, and MUST report the sources it skipped rather than
dropping them silently.

#### Scenario: [FMC-SCN-008] Merge mode sends one card for a friend target

- **WHEN** a two-message set is forwarded in merge mode with a note to a friend
  conversation
- **THEN** exactly one card POST is issued plus one note message, and the card carries
  both messages in selection order

#### Scenario: [FMC-SCN-009] Merge refuses fewer than two sources before sending

- **WHEN** a single-message source set is forwarded in merge mode
- **THEN** the plan reports `merge-too-few`, the picker shows the localized reason, and no
  request leaves the client

### Requirement: [FMC-REQ-005] Target-class policy never degrades silently

The Bot target SHALL keep the existing `ref` payload — one frame carrying N refs — and
MUST NOT receive a card. The device target SHALL forward per message and MUST NOT carry a
card, and the picker MUST state that reason when merge is selected for a device target
instead of sending per-message under a merged label.

#### Scenario: [FMC-SCN-010] Bot target stays on refs

- **WHEN** a two-message set is forwarded to a Bot target in merge mode
- **THEN** the planner reports `merge-unsupported-bot`, the picker shows the localized
  reason, and one frame carrying N refs is the payload when the user forwards anyway in
  per-message mode

#### Scenario: [FMC-SCN-011] Device target states the per-message reason

- **WHEN** a message set is forwarded to a device conversation with merge selected
- **THEN** the planner reports `merge-unsupported-device`, the confirm card shows the
  localized reason, and nothing is sent until the user switches to per-message

### Requirement: [FMC-REQ-006] A card is re-forwardable and quotable as a message

A card message SHALL be re-forwardable and quotable through the pre-existing mechanisms,
using its own message id, its digest `body` and its `nfmsg://` locator. Re-forwarding a
card MUST pack it as a single source at depth one, labelled with the previous card's
source conversation name, and MUST NOT build a nested card structure.

#### Scenario: [FMC-SCN-012] Re-forwarding a card packs it as one source

- **WHEN** a card message is included in a new forward set and sent as a card
- **THEN** the new card lists the previous card as exactly one entry carrying the previous
  card's digest and conversation label, with no nested card object anywhere in the payload

#### Scenario: [FMC-SCN-013] Quoting a card uses the existing quote path

- **WHEN** a card message is quoted from the bubble menu or multi-select
- **THEN** the quote block carries the card's digest body and message id through the
  pre-existing quote mechanism, with no new quote type

### Requirement: [FMC-REQ-007] Externally-bound bridges receive the digest unchanged

The outbound social bridge text for a card SHALL be byte-equal to the card's digest
`body`, so a channel that does not understand `kind` still delivers the content and needs
no change.

#### Scenario: [FMC-SCN-014] Bridge text equals the digest

- **WHEN** a card message is delivered through an external social bridge
- **THEN** the delivered text is byte-equal to the card's `body` digest and the bridge
  code is unchanged by this capability
