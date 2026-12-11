# Design: S5 Cron, Ephemeral One-Shot, and Active Task Badge

1. `CronExpression` (`nebflow.core.eventtask.CronExpression`):
   - Parses 5-field cron (`minute 0-59`, `hour 0-23`, `dom 1-31`, `month 1-12`, `dow 0-7` where 0/7 = Sunday).
   - Evaluates `nextFireAfter(afterMs, zone)` and `nextNFires(afterMs, n, zone)` using `ZonedDateTime`.
2. `EventTriggerSpec.Scheduled`:
   - Adds `cron: Option[String] = None` with backward-compatible circe codec.
   - `EventTaskService.settleOnClaim` uses `CronExpression` when `cron` is `Some`, skipping missed periods and firing once; idle streak updates `idleStreak` and `reviewFlag` without down-freqing cron.
   - `EventTaskService.claimForFire` filters out one-shot tasks (`repeat = None && cron = None`) that settle to `Completed` within the same `store.mutateAll` transaction. `Failed` tasks are never auto-pruned.
3. `EventTaskStore.pruneCompleted()`:
   - Idempotent atomic removal of `EventTaskStatus.Completed` rows, invoked at `EventTaskService.start()` and mirrored in `scripts/prune-completed-event-tasks.mjs`.
4. Frontend:
   - `todoV2Panel.js`: `cron` chip in repeat row, `#v2-auto-when` cron input + `previewEventTask` next-N fires preview, cron pill and `failed` status styling in `renderAutoRow`.
   - `scheduled-task.js` + `index.html` + `chatChrome.js`: unified `updateBadge()` updating `#reminder-btn .reminder-badge` and `[data-bot-action="auto-tasks"] .bot-pill-badge` on desktop and mobile.
