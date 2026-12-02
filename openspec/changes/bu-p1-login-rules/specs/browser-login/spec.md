## ADDED Requirements

### Requirement: [BLR-REQ-001] Login rules shared with the seed skill

`browser_login` SHALL read `<browser-use home>/config/login-rules.json` — the same file the seed browser-session skill uses. A rule is `{name?, hostPattern, successUrl?, successSelector?}`; entries with an invalid `hostPattern` regex SHALL be dropped and the rest kept; a missing or malformed file SHALL yield no rules (fail-open, seed-caliber). Matching SHALL test the URL host against each rule's `hostPattern` in file order and take the first hit; an unparseable URL matches nothing.

#### Scenario: [BLR-SCN-001] Rule file failures degrade to the heuristic, never to errors

- **WHEN** the config file is missing, malformed, or contains one invalid regex entry among valid ones
- **THEN** the remaining valid rules still match, and with no match the heuristic criteria apply

### Requirement: [BLR-REQ-002] Criteria precedence and evaluation

Criteria SHALL be composed with seed precedence: explicit flags > per-host rule > heuristic. An invalid explicit `success_url` regex SHALL be an explicit error. Evaluation SHALL pass when the success URL regex hits (full URL), else when the success selector is present on the page; with neither set, the heuristic passes only on page state `OK` — ANTIBOT / CAPTCHA / LOGIN never pass.

#### Scenario: [BLR-SCN-002] Antibot is never waved through

- **WHEN** the page state is ANTIBOT (or CAPTCHA / LOGIN) under heuristic criteria
- **THEN** the criteria are not met and the verb reports `LOGIN_ASSISTANCE_NEEDED`

### Requirement: [BLR-REQ-003] Two-phase human-assisted receipt

`browser_login` (trusted identity, plugin engine-tools whitelist) SHALL return JSON with `phase = LOGIN_OK` (login receipt; task may proceed) or `LOGIN_ASSISTANCE_NEEDED` (a human completes the login/captcha in the visible Chrome window; the model re-calls, optionally polling with `wait_ms` capped at 30000). The verb SHALL never fill credentials or type into password fields, SHALL report the URL query-redacted, and SHALL touch no console-login UI / CLI entry / gateway single-flight slot.

#### Scenario: [BLR-SCN-003] Detection reports the criteria source and the handoff

- **WHEN** detect-only (`wait_ms=0`) runs on a login wall with a per-host rule present
- **THEN** the reply is `LOGIN_ASSISTANCE_NEEDED` with `source = login-rules.json:<name|hostPattern>` and instructions for the human handoff
