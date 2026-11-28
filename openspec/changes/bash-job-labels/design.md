# Design

Bash job IDs use the existing foreground budget when timeout is absent. Explicit timeouts are clamped to an injectable minimum (production default 60 seconds, matching the sleep-poll default threshold); the result discloses the clamp. Completion still ends the wait early. Summaries use `default` when the budget is not available to the input-only summary function. Cancellation remains independent. The test harness injects shorter minima only in isolated tests.
