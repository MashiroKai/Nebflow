# Design — plugin mounts ride the tool-approval mechanism

## D1 — Why a pseudo tool in the existing decision table

The mount is not a registered tool, but the question it asks is exactly the one the decision table
already answers: *does this action need a human in this safety mode?* Putting the name into
`ToolReversibility` (beside the edit-tool and Bash branches) keeps **one** authority for the gate
and its reason. A second `if auto-all then allow` in the mount route is what produced the reported
bug — deleting it, not duplicating it, is the fix.

`auto-all ⇒ None` is not a special case added here: it is the table's existing first branch. The
mount therefore inherits "全部放行 ⇒ 不弹卡" and the same reason plumbing for the other two modes.

## D2 — Same frame, same wait, same withdrawal

| Concern | Before (mount route) | Now |
| --- | --- | --- |
| gate | always card | `ToolReversibility.askReason` |
| frame | hand-built `Json.obj` (`dangerLevel: 1`) | `PermissionCardDetail.frame` (same as `askUserPermission`) |
| wait | `deferred.get.timeout(waitSecs)` from the CLI | `AgentCore.awaitPermissionDecisionBounded(…, AgentCore.permissionWaitTimeoutMs, …)` |
| timeout | `CloseRequest` (slot destroyed, card gone) | `InteractionHub.markWaitTimedOut` → `TimeoutRequest` (slot retained, card answerable) |
| denial text | ad-hoc | `AgentCore.denialMessage` |
| timeout text | ad-hoc English | `AgentCore.permissionWaitTimedOutMessage` |

`markWaitTimedOut` is now the single withdrawal point; `AgentSessionExecution` delegates to it, so the
tool path and the mount path cannot drift into two timeout semantics again.

A timeout means fail-closed for the **caller**: the HTTP response reports the standard timeout text.
Because the slot is retained (standard contract), a late "allow" click still takes effect — a forked
continuation performs the mount and notifies the session. That is the same promise the standard card
makes ("卡片保留，用户仍可迟到答复"), kept truthfully for this card too.

## D3 — The escalation option

The card frame carries the real effective mode. In `confirm-edits` / `auto-edits` the standard
renderer offers "允许并切换到全部放行"; `handlePermissionAnswer` already applies `upgradeMode`
through `applyPermissionUpgrade` for **any** permission requestId, so one click persists `auto-all`
and every later mount takes the `None` branch. No new frame field, no second derivation site.

## D4 — What is intentionally not copied

`WaitingForUser` registry marks are not sent: the standard path marks a **paused turn**, while a CLI
mount pauses an HTTP request, and forcing `Processing` afterwards would misreport an idle session.
The session is still woken by the mount's `ImmediateInput` notification.

## D5 — Test seam

`AgentCore.permissionWaitTimeoutMs` reads `nebflow.permission.wait.timeoutSec` (system property)
before `NEBFLOW_PERMISSION_WAIT_TIMEOUT_SEC`. The property exists so a test JVM can compress the wait
in-process; production configuration stays the environment variable.
