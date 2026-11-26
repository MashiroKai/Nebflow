# Event-triggered task panel: data contract

## Scope

Add an event-task query alongside the existing scheduled-task WebSocket query, without changing existing scope responses or scheduling semantics. A future UI will consume the new scope. Human creation and migration are separate implementation steps.

## Scenarios

- `listScheduledTasks` with `scope: event-tasks` returns pending non-todo scheduled tasks across sessions, including paused tasks, with time, repeat, condition, project and creator origin. Existing `tool` and `user` origins map to agent and user; missing or other historical origins are unknown.
- Existing `scope: all` and session-specific responses retain their previous fields and behavior.
- `TodoUnifyFramesSpec` exercises the new frame and checks existing responses remain identical around the query. Migration compatibility requires additional tests in the migration step.
