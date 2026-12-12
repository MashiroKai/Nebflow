## ADDED Requirements

### Requirement: [PMU-REQ-001] An auto-all application mounts plugins without a card

A session plugin mount SHALL be approved by the same decision function that governs tool approval
(`ToolReversibility.askReason`), and when the effective safety mode is `auto-all` that decision SHALL
be "no human needed" — the mount SHALL proceed with zero permission frames raised and zero
interaction slots left behind.

#### Scenario: [PMU-SCN-001] auto-all mount raises no card and completes

- **WHEN** a live session mounts a trusted, dispatch-allowed, not-yet-mounted plugin while the
  effective safety mode is `auto-all`
- **THEN** the mount SHALL complete without any `askPermission` frame reaching the root window and
  without a pending interaction slot, and the session ledger SHALL record the mount.

### Requirement: [PMU-REQ-002] Other modes use the standard permission card, option set included

When the effective mode requires human approval, the mount SHALL present the standard permission card:
the frame assembled by the tool-approval assembler (`type`, `toolName`, `dangerLevel`, `safetyMode`,
`permDetail` with the decision's gate and rule id), rendered at the requesting session's root, with the
standard escalation option whose selection persists `auto-all` — after which later mounts take the
no-card branch.

#### Scenario: [PMU-SCN-002] confirm-edits mount presents the standard card and mounts on approval

- **WHEN** the same mount runs in `confirm-edits`
- **THEN** a single `askPermission` frame SHALL be raised carrying the mount tool name, the effective
  mode, the danger level derived from the shared level projection and a `permDetail.reason` whose gate
  and rule id come from the decision table, and answering "allow" SHALL mount the plugin.

#### Scenario: [PMU-SCN-003] An escalation on this card ends the card for later mounts

- **WHEN** the user answers the mount card with the "allow and switch to auto-all" option
- **THEN** the application-level mode SHALL become `auto-all` (the existing single upgrade path) and
  every subsequent mount SHALL behave as [PMU-SCN-001].

### Requirement: [PMU-REQ-003] A denied mount writes nothing

A denial on the mount card SHALL fail closed: no ledger entry, no MCP acquisition, and the refusal
text SHALL come from the shared denial wording.

#### Scenario: [PMU-SCN-004] Denying the card leaves the ledger untouched

- **WHEN** the user answers the mount card with "deny"
- **THEN** the request SHALL return a refusal using the standard denial text and the plugin SHALL NOT
  appear in the session's mount ledger.

### Requirement: [PMU-REQ-004] Waiting and timeout behave exactly like the tool permission card

The mount's wait SHALL use the same bounded primitive and the same timeout source as tool approval
(`NEBFLOW_PERMISSION_WAIT_TIMEOUT_SEC`), SHALL fail closed on expiry with the shared timeout wording,
and SHALL withdraw via the card-retained timeout command (`TimeoutRequest`) rather than destroying the
slot — so a late "allow" still mounts.

#### Scenario: [PMU-SCN-005] Expiry fails closed while the card stays answerable

- **WHEN** the configured wait expires with no answer
- **THEN** the request SHALL fail closed with the standard timeout message, the interaction slot SHALL
  remain registered and marked timed out, and a later "allow" SHALL still mount the plugin and notify
  the session.
