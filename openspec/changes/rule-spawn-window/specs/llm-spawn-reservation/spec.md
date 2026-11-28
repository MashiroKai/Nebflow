## ADDED Requirements

### Requirement: [RSW-REQ-001] A reservation window admits exactly one spawn per key

While a rule-pinned spawn holds a reservation for a key and its ticketed actor does not yet exist,
the engine SHALL reject a second independent spawn for the same key with `spawn-already-reserved`
and SHALL NOT create a second actor or replace the reserved state. Once the first spawn completes
and its actor stops, the ledger SHALL be empty for that key so a later spawn succeeds.

#### Scenario: [RSW-SCN-001] A same-key request during the window is rejected without a second actor

- **WHEN** a first pinned spawn is paused after the reservation and a second independent spawn for
  the same key arrives
- **THEN** the second spawn fails with `spawn-already-reserved`, no second actor is created, and
  after the first actor stops the ledger is empty.

#### Scenario: [RSW-SCN-002] Duplicate reservations never overwrite live or reserved state

- **WHEN** a duplicate reservation is attempted for a key that is already reserved or already owned
- **THEN** the attempt is rejected and the existing reserved/live entry is preserved unchanged.

### Requirement: [RSW-REQ-002] Every exit from the window settles the ticket exactly once

The engine SHALL release the reservation on success, failure before actor creation, cancellation
before actor creation, and on a supervisor's stop-triggered restart. The release SHALL run at most
once per ticket across the release path and the outer termination fallback, including cancellation
before the supervised loop starts, and a release that is held SHALL NOT block other keys.

#### Scenario: [RSW-SCN-003] Failure and cancellation release the quota for retry

- **WHEN** the injected pre-creation effect fails, or the spawn is cancelled before actor creation
- **THEN** the ticket is settled once and a subsequent same-key spawn succeeds, and its eventual
  termination leaves the ledger empty.

#### Scenario: [RSW-SCN-004] A supervisor restart waits for the old ticket release

- **WHEN** a supervised actor exits while its ticket release is held
- **THEN** the same-key restart waits for that release instead of failing permanently on an existing
  reservation.

### Requirement: [RSW-REQ-003] The ticket is released before a watcher is notified

A ticketed actor's termination notification SHALL be delivered only after its ticket has been
released, and ordinary spawn termination ordering SHALL remain unchanged.

#### Scenario: [RSW-SCN-005] Watcher sees a released reservation

- **WHEN** a watcher receives a ticketed actor's termination notification and immediately spawns a
  same-key successor
- **THEN** the successor finds no live reservation, and the ticket effect has executed exactly once.

#### Scenario: [RSW-SCN-006] An actor that terminates before spawn returns does not resurrect its reservation

- **WHEN** a ticketed actor terminates before the spawn call returns
- **THEN** its reservation is not resurrected and the ledger stays consistent.
