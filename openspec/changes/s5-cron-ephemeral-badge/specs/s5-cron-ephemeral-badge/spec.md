## ADDED Requirements

### Requirement: [S5CEB-REQ-001] 5-field cron schedule evaluation and catch-up

`CronExpression` and `EventTaskService` SHALL parse and evaluate standard 5-field cron expressions (`minute hour dayOfMonth month dayOfWeek`) in the system timezone, validate expressions strictly in `EventTaskTool` and WebSocket handlers, preview next-N fires via `previewEventTask`, and claim missed periods once without duplicate firing or altering the explicit cron schedule on idle streak.

#### Scenario: [S5CEB-SCN-001] Valid 5-field cron schedule evaluation

- **WHEN** a scheduled event task is created or updated with a valid 5-field cron expression
- **THEN** the expression is accepted, next fire timestamps are computed in the system timezone, and missed periods catch up once on claim

### Requirement: [S5CEB-REQ-002] Ephemeral one-shot task pruning and failed task retention

`EventTaskService.claimForFire` SHALL atomically remove non-recurring one-shot tasks (`repeat = None`, `cron = None`) upon firing completion, while `failed` tasks SHALL remain persisted and prominently marked until manually deleted, and `EventTaskStore.pruneCompleted` SHALL clean up legacy `completed` rows idempotently at startup.

#### Scenario: [S5CEB-SCN-002] One-shot completion pruning vs failed retention

- **WHEN** a non-recurring one-shot task completes or fails during `claimForFire`
- **THEN** a completed one-shot task is removed from `event-tasks.json` whereas a failed task remains persisted until manual deletion

### Requirement: [S5CEB-REQ-003] Active running task count badge on desktop and mobile

The UI SHALL display the real-time count of `running` event tasks as a badge on the auto-task icon across desktop and mobile topbars, updating on `eventTasksUpdated` and hiding the badge when the count is zero.

#### Scenario: [S5CEB-SCN-003] Badge visibility and count update

- **WHEN** the number of `running` event tasks changes and `eventTasksUpdated` is received
- **THEN** the desktop and mobile auto-task badges reflect the current count when positive and are hidden when zero
