# Tasks: S5 Cron, Ephemeral One-Shot, and Active Task Badge

- [ ] Add `CronExpression.scala` parser/evaluator and extend `EventTriggerSpec.Scheduled` with `cron`
- [ ] Update `EventTaskService`, `EventTaskStore`, `EventTaskTool`, and `WsTasksWorkspaceHandlers` for cron, ephemeral one-shot prune, and `pruneCompleted`
- [ ] Update `UiMessageScheduleSpec.scala:20` comment and add `EventTaskE2ESpec.scala` cases (cron >=3, ephemeral/failed/prune >=3)
- [ ] Update `todoStore.js`, `todoV2Panel.js`, `scheduled-task.js`, `index.html`, `chatChrome.js`, and CSS for cron preview, `failed` display, and desktop/mobile badge
- [ ] Add Playwright E2E tests in `tests/event-task-e2e.spec.mjs` and capture 3-viewport evidence screenshots
- [ ] Run Scala tests, `scalafmtCheckAll`, `npm run build`, frontend gates, and Playwright E2E
