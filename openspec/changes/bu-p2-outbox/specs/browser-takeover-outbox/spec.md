## ADDED Requirements

### Requirement: [ATO-REQ-001] Claim rows are the durable outbox (atomic enqueue)

The takeover completion bridge's timed-out claim (`takeover-late-claimed`) SHALL be journaled in the same lock-critical section as its late-answer payload (`decision` field) — a claim is always accompanied by its outbox entry, so a crash between claim and delivery loses nothing.

#### Scenario: [ATO-SCN-001] Claim row carries the payload atomically

- **WHEN** `finishTakeover` claims a timed-out request (`LateClaimed`)
- **THEN** the single `takeover-late-claimed` journal row embeds the `TakeoverDecision` payload, and the correlation id appears in `takeoverOutboxPending()` until a `takeover-outbox-done` row exists

### Requirement: [ATO-REQ-002] Single drain with honest settlement and dedupe

Delivery of an outboxed late reply SHALL go only through the drain single point `drainOutboxedTakeoverReply`: an unknown correlation id settles the outbox (no poison re-scan); a real delivery row (`late-reply`, from the root late-reply leg or a previous drain) settles idempotently WITHOUT a second delivery; otherwise it delivers via `deliverLateReply` and marks done only on persisted success — a failed delivery stays in the outbox for the next sweep. The completion-bridge call site SHALL NOT call `deliverLateReply` directly.

#### Scenario: [ATO-SCN-002] Root late reply arriving first is deduped

- **WHEN** the root's regular late-reply leg has already delivered (a `late-reply` row exists) and the drain runs for the claimed id
- **THEN** the drain settles the outbox, no second `late-reply` row is written, and the claim id leaves `takeoverOutboxPending()`

#### Scenario: [ATO-SCN-003] Undelivered claims deliver exactly once

- **WHEN** a claimed id has no delivery row and the drain delivers to the worker mailbox
- **THEN** the mailbox holds one completion notice for the correlation id, exactly one `late-reply` row exists, and the outbox is settled

### Requirement: [ATO-REQ-003] Boot sweep re-delivers un-settled outbox entries

`recoverPending` (the existing startup replay leg) SHALL drain every un-settled outbox entry after its pending replay, so a crash after claim but before delivery is healed on the next engine start without new timers or wiring.

#### Scenario: [ATO-SCN-004] Restart re-delivery and idempotent re-runs

- **WHEN** the engine restarts with a claimed-but-unsettled outbox entry (or the sweep runs again after a settled one)
- **THEN** the worker receives the completion notice (first run) and repeated sweeps neither duplicate the notice nor leave the entry pending

### Requirement: [ATO-REQ-004] Dedupe keys on real deliveries, not the claim marker

`RequestState.lateReplyDelivered` SHALL be true only when a real `late-reply` row exists; the claim row MUST NOT satisfy the dedupe key (claiming is enqueueing, not delivering).

#### Scenario: [ATO-SCN-005] Claim marker never masquerades as a delivery

- **WHEN** `requestState` is read after a claim but before any delivery, and again after a delivery
- **THEN** `lateReplyDelivered` is false in the first reading and true in the second
