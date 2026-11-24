## ADDED Requirements

### Requirement: [BJW-REQ-001] Bounded background wait
Bash SHALL treat a non-cancellation background job ID as a bounded wait, and SHALL clamp an explicit timeout below the configured minimum while disclosing the clamp.

#### Scenario: [BJW-SCN-001] Short timeout on a running job
WHEN a running background job is awaited with a timeout below the minimum THEN the tool waits up to the minimum, returns early if the job completes, and reports the clamp.

#### Scenario: [BJW-SCN-002] Summary of job calls
WHEN a background job call is summarized THEN it identifies a wait and its requested timeout or default, or identifies cancellation.
