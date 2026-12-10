## ADDED Requirements

### Requirement: [PPC-REQ-001] A binding row renders its reading; an unreadable one shows unknown without explanatory copy

Every binding row (GitHub, Google) SHALL render on both mobile and desktop profile surfaces in the same form as other identity rows. A readable binding renders its real value; an unreadable one renders 「未知」 with no explanatory sentence next to it. The shared gap sentence (`bindingGapNote()`) SHALL appear only when the GitHub reading is absent while signed in, and never when signed out.

#### Scenario: [PPC-SCN-001] A binding row is always present; only the readable-absent GitHub row explains itself

- **WHEN** a profile surface lists the bindings
- **THEN** the Google binding row is rendered on both surfaces
- **AND** the Google row renders the Logto reading relayed by the server; missing, failed or timed-out reads show 「未知」 with no explanatory sentence
- **AND** when the GitHub reading is absent, the GitHub row renders 「未知」 with the single shared gap sentence
- **AND** when the GitHub reading is present, no gap sentence renders
- **AND** the signed-out state produces no gap sentence

#### Scenario: [PPC-SCN-002] The Google row takes the real value once the account service exposes it

- **WHEN** the gateway exposes the Logto social binding state in `status.device.google`
- **THEN** the Google row shows the real reading through `getIdentityReadout().google`
- **AND** no profile-page markup changes are required
