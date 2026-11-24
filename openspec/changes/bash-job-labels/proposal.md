# Bash background job card labels

## Intent
Distinguish bounded waits, immediate queries and cancellations in Bash tool summaries without changing execution or parameter behavior. Historical transcripts retain their recorded labels.

## Scenarios and acceptance
- An ID with numeric timeout displays `Bash(bgwait <id>, <seconds>s)`; fractional seconds are retained.
- An ID alone displays `Bash(query job <id>)`.
- An ID with cancellation true displays `Bash(bgcancel <id>)`; cancellation wins in invalid conflicting input too, without changing validation.
- Tool description names the three forms and prohibits polling with bare queries.

## Implementation and verification
`BashTool.summarize` and its description implement the delta; `BashToolSpec` asserts the three labels and conflicting-input precedence. The current reload fixture reflects cancellation labels; the legacy replay remains historical. Run the focused Scala suite and related tests after the sbt freeze is lifted, including a negative control against the original implementation.
