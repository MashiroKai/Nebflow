# Design — rule spawn reservation window verification

## Problem the verification addresses

A rule-pinned spawn reserves a concurrency ticket before the ticketed actor exists. Two failure
modes were only reproducible with real components, not with the ledger mocked out:

- a second independent spawn for the same key while the first is inside the reservation window
  must be rejected (`spawn-already-reserved`) instead of creating a second actor, and
- the ticket must be **released** on every exit of that window — success, failure, cancellation,
  and the supervisor's stop-triggered restart — otherwise the key stays reserved forever and every
  later spawn fails.

## Approach: an immutable effect seam, production-inert

Both observations need a deterministic pause *inside* the window. Rather than mock the ledger, two
immutable `IO[Unit]` fields are added to `SharedResources` with `IO.unit` defaults:

- `beforeTicketedSpawn` — runs after the reservation succeeds and before the real ticketed actor
  creation, inside the cancelable section (`IO.uncancelable { poll => … }`), so a test can hold the
  window open, fail it, or cancel it;
- `beforeTicketRelease` — runs at the ticket-release point, **outside** the ledger lock and ahead of
  the real release, so a test can observe ordering (release before watcher notification, release
  before the actor is created) and can hold the release to exercise the supervisor restart path.

Because both default to `IO.unit` and both are constructor parameters nobody in production passes,
runtime behavior is unchanged; the seam exists only for tests. The fields are `val`s in the case
class: a caller cannot mutate the window's behavior halfway through a spawn.

## Ordering decisions

- Release happens before the watcher is notified of termination: a watcher that reacts by spawning a
  same-key successor must not observe a reservation that is already dead. An outer termination
  finalizer stays as a fallback so the ticket effect fires at most once across both finalizers,
  including a cancellation before the loop starts.
- The release gate sits outside the ledger lock: a paused release must not block unrelated keys.
- A stop-triggered restart of a supervised actor waits for the old ticket's release instead of
  failing permanently on an existing reservation.

## Out of scope

Root pinning, runtime reconciliation, new join APIs, and any behavior change outside the
reservation window. Acceptance uses the real `SharedResources`, `ProviderConcurrency` and
`LocalActorSystem` with explicit negative controls; failures *inside* `LocalActorSystem` itself are
not demonstrated here.
