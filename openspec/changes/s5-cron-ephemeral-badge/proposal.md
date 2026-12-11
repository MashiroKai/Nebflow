# S5: Cron Expressions, Ephemeral One-Shot Tasks, and Active Task Badge

## Summary
- **Cron Expression Support**: Standard 5-field cron expressions (`minute hour dayOfMonth month dayOfWeek`) with `*/n`, `a-b`, `a,b`, and `*` in system timezone, strict validation in `EventTaskTool` and WebSocket handlers, next-N fire preview via `previewEventTask`, zero-duplicate `claimForFire`, catch-up once on missed periods, and `reviewFlag` on idle streak without altering the explicit cron schedule.
- **Ephemeral One-Shot Tasks**: Non-recurring (`repeat = None`, `cron = None`) tasks are atomically removed from `event-tasks.json` inside `claimForFire` upon firing completion. `failed` tasks remain persisted and prominently marked in the panel until manually deleted. Includes idempotent legacy `completed` cleanup on startup (`EventTaskStore.pruneCompleted`) and standalone backup+prune script.
- **Active Task Badge**: Real-time `running` task count badge on the auto-task icon across desktop (`#reminder-btn` and `#bot-topbar-pill [data-bot-action="auto-tasks"]`) and mobile (`#bot-mobile-topbar-pill [data-bot-action="auto-tasks"]`), hidden when count is 0, updated on `eventTasksUpdated`.
- **S4 Follow-up**: Update stale `ScheduledTaskService` comment in `UiMessageScheduleSpec.scala:20` to `EventTaskService.injectAndBroadcast`.
