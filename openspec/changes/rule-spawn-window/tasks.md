# Tasks

- [x] Add the immutable test-only effects `beforeTicketedSpawn` and `beforeTicketRelease` to
      `SharedResources` with `IO.unit` defaults; production callers do not supply them.
- [x] Run `beforeTicketedSpawn` after the reservation and before the real ticketed actor creation,
      inside the cancelable section.
- [x] Run `beforeTicketRelease` at the release point, outside the ledger lock and ahead of the real
      release.
- [x] Release the ticket before the watcher is notified of termination, with an outer termination
      finalizer as a fallback that keeps the effect at-most-once across both paths and on
      cancellation before the loop starts.
- [x] Prove with real components that a same-key independent spawn is rejected while the window is
      open, and that success, failure, cancellation and the supervisor stop-triggered restart each
      leave the ledger empty so a later spawn succeeds.
- [ ] Root pinning, runtime reconciliation and new join APIs (explicitly out of scope).
