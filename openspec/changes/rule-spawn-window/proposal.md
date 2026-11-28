# Rule spawn reservation window verification

## Scope and rationale

A rule-pinned spawn reserves a ticket before creating its actor. Verify that a second independent spawn for the same key is rejected while the reservation is in flight, and that a failed or canceled spawn releases its reservation so a subsequent independent spawn can succeed. This records the Spider ruling pending author confirmation; it does not retroactively specify the branch's earlier changes.

Add an immutable, test-only effect injected into SharedResources with an IO.unit default, run after reservation and before the real ticketed actor creation inside the cancelable section. Production callers do not supply it. It does not change normal runtime behavior. The test injection precedes actor creation and does not demonstrate failures inside LocalActorSystem.

## Observable scenarios

- Given a first pinned request paused after reservation, when an independent same-key request arrives, it immediately fails with `spawn-already-reserved` without creating a second actor. After the first completes and stops, the ledger is empty.
- Given a pinned request paused after reservation, when the injected effect fails, the ticket is settled once; a subsequent same-key request succeeds and its eventual termination leaves the ledger empty.
- Given a pinned request paused after reservation, when the request is canceled, the ticket is settled once; a subsequent same-key request succeeds and its eventual termination leaves the ledger empty.

- Given a supervised actor that exits while its ticket release is held, its same-key restart must not permanently fail on an existing reservation. The ticket-release test gate defaults to IO.unit and sits outside the ledger lock; production callers do not inject it. The crash and ordinary stop triggers must be distinguished.
- When a watcher receives a ticketed actor's termination notification, the ticket must already have been released; an outer termination finalizer remains as a fallback. The original ticket effect executes at most once across both finalizers, including cancellation before the loop starts. Ordinary spawn termination ordering remains unchanged.

Acceptance uses real SharedResources, ProviderConcurrency and LocalActorSystem, with explicit assertions and focused negative controls. Root pinning, runtime reconciliation, new join APIs and earlier branch changes are out of scope.
