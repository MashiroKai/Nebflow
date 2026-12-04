# Test-suite shared registry isolation (draft)

## Problem and evidence boundary

A combined testOnly invocation observed an extra `kill-chan-job` in the global background-task snapshot asserted by AgentControlToolSpec. TaskStuckWatcherControlledKillSpec reuses that ID across four registrations; its final negative case intentionally observes a live entry but does not clean it. Removing that final residual after observation made one combined invocation green; removing only the first negative residual did not. The remaining ablations and repeated baseline have not yet run. This is a proposed test-harness change, not a claim that every intermittent failure shares this cause.

## Decision and alternatives

Primary candidate: bracket each test-owned registry entry with unconditional unregister, and add a test-level guard that fails on an entry left behind rather than silently clearing it. Preserve the test's in-body assertion that the entry survives the scan. The guard must run on success, failure and cancellation and identify entries introduced by that test without deleting unrelated registrations. This preserves same-JVM testing, makes leaks visible, and has low runtime cost. A single specific fixture cannot prove coverage of every other registry or every test; broaden only with evidence and safe concurrency semantics.

Fallback: one forked JVM per suite isolates JVM globals without changing guard task syntax, but incurs JVM startup/memory costs and can hide leaked global state and cross-suite bugs. It also cannot repair races within one suite or prove whole segment equals single class. Automatic silent registry cleanup has lower startup cost but can mask defects; prefer explicit failing guard and cleanup after recording failure.

## Acceptance scenarios

- Given a registered probe survives an intended negative test, when that test ends in success, failure or cancellation, its own registration is unregistered and no unrelated entry is removed.
- Given a deliberately unregistered probe remains at the guard boundary, the guard reports its identity and fails; the negative control must actually run red, then restoration must pass.
- The known original combined segment and ProviderConcurrencyFallbackSpec original segment each pass three consecutive guarded invocations. A green run is not proof of all possible concurrency schedules.
- Existing isolated-sbt whitelist and task syntax are unchanged; no production process is touched.

## Work remaining

Run each same-invocation registration ablation and matching no-ablation control, verify execution order and actual registry contents, then finalize the fixture scope. Establish negative-control sensitivity and all acceptance runs; independently diagnose any remaining failure. Capture run identities from command.json and preserve evidence outside the checkout.
