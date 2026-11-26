# Bash background waits

## Intent
Unify job-id calls as bounded waits or cancellation. A bare ID already waits for the configured foreground budget; preserve that behavior. Block near-immediate polling via explicit timeout by clamping it to the injectable 60-second production minimum and reporting the clamp.

## Acceptance
- A bare ID displays `Bash(bgwait <id>, default)` and waits for the configured budget.
- A numeric timeout displays `Bash(bgwait <id>, <seconds>s)`; cancellation displays `Bash(bgcancel <id>)`.
- Explicit wait limits below the minimum are clamped and the response says so. Completion before the deadline returns immediately.
- Tests preserve legacy fast-sampling behavior only through an explicitly injected test minimum, and cover production defaults and the clamp.

## Verification
`BashToolSpec` covers summaries and clamp; the four existing sampling suites inject their minimum. Scala tests and a negative control against the old implementation must run after the sbt freeze is lifted. Legacy replay fixture retains historical labels.
