## MODIFIED Requirements

### Requirement: [PIC-REQ-003] A binding row renders its reading; an unreadable one shows unknown without explanatory copy

Every binding row (GitHub, Google) SHALL render on both profile surfaces (mobile profile page and desktop profile face) in the same form as the other identity rows. A binding reading the client has, it renders as the real value. A binding the client has no readable source for renders the unknown reading (「未知」) and SHALL NOT carry an explanatory sentence next to the row. The gap sentence (`bindingGapNote()`, one source shared by every identity surface) SHALL appear only for the GitHub binding when that reading is absent while signed in. The signed-out state produces no gap sentence.

Supersedes the previous wording of PIC-REQ-003 (profile-complete), which required an unknown reading plus a gap sentence for every unreadable binding, and the interim wording of this change which hid the Google row (reversed 2026-11-21 by author review: 「谷歌绑定为什么没了？要也显示出来呀」).

#### Scenario: [PIC-SCN-003] A binding row is always present; only the readable-absent GitHub row explains itself

- **WHEN** a profile surface lists the bindings
- **THEN** the Google binding row is rendered on both surfaces
- **AND** while this client has no Google source the Google row shows 「未知」 with no explanatory sentence
- **AND** when the GitHub reading is absent, the GitHub row renders 「未知」 with the single shared gap sentence
- **AND** when the GitHub reading is present, no gap sentence renders
- **AND** the signed-out state produces no gap sentence

#### Scenario: [PIC-SCN-003-GOOGLE] The Google row takes the real value once the account service exposes it

- **WHEN** the account service exposes the social binding state on the client (see proposal, website-side requirement)
- **THEN** the Google row shows the real reading through `getIdentityReadout().google`
- **AND** no profile-page markup changes are required

## Non-normative: editor guidance

- The explanatory paragraphs under the account card (mobile hint and desktop official-site sentence)
  are removed. The profile page carries no editing instructions; the only outbound affordance is the
  avatar website entry defined by PIC-REQ-004.
