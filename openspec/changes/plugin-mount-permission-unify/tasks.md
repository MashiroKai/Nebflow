# Tasks — unify plugin mount approval with the permission card

## 1. Delete the private approval leg

- [x] 1.1 `PresenceRoutes.mountPluginIntoSession`: drop the unconditional card, the `waitSecs`
      parameter and the `deferred.get.timeout(waitSecs)` wait.
- [x] 1.2 Drop the `CloseRequest` timeout withdrawal (slot is retained now).
- [x] 1.3 Drop the hand-built `askPermission` `Json.obj` (frame comes from the shared assembler).
- [x] 1.4 `stand plugin mount --wait-secs`: parameter, route field and clamp removed.
- [x] 1.5 Delete the stale `permission-landing P1` CloseRequest doc block above
      `markPermissionRequestTimedOut` (superseded by the card-retained semantics).

## 2. Converge on the standard mechanism

- [x] 2.1 `ToolReversibility`: `SessionPluginMountToolName` + `AlwaysConfirmTools` branch ⇒ `None` in
      `auto-all`, named reason otherwise.
- [x] 2.2 `PermissionCardDetail.frame`: single `askPermission` assembler; `askUserPermission` uses it.
- [x] 2.3 `InteractionHub.markWaitTimedOut`: single `TimeoutRequest` withdrawal point;
      `AgentSessionExecution.markPermissionRequestTimedOut` delegates to it.
- [x] 2.4 `AgentCore.permissionWaitTimedOutMessage`: single timeout wording, used by both paths.
- [x] 2.5 `mountAfterCard` / `mountApproved`: gate → standard card → bounded wait → (approved |
      denied | timed-out-with-late-approval) with one shared mount leg.
- [x] 2.6 `chat.js`: the escalation ladder offers auto-all on the mount card.

## 3. Tests

- [x] 3.1 `PluginMountPermissionUnifySpec`: auto-all ⇒ zero card frames, zero slots, mounted.
- [x] 3.2 Same spec: confirm-edits ⇒ standard frame (toolName/mode/dangerLevel/permDetail gate and
      rule id), approve ⇒ mounted.
- [x] 3.3 Same spec: auto-edits ⇒ deny ⇒ 400 with the standard denial text, ledger untouched.
- [x] 3.4 Same spec: timeout via `permissionWaitTimeoutMs` (1s), slot retained with `timedOut`,
      late allow still mounts.
- [x] 3.5 `AgentLoadMountE2ESpec`: pin `safety.defaultMode = confirm-edits` (its chain is the card
      leg; the startup default `auto-all` now correctly skips the card).
- [x] 3.6 Affected suites green (`ToolReversibility`, `PermissionCardDetail`, `PermissionUpgrade`,
      `PermissionWaitBounded`, `PermissionDenialMessage`, `SafetyModeGlobalOnly`,
      `PluginMountRequest`, `SessionPluginMounts`, `InteractionHub*`, `McpPermissionReplay`,
      `AgentLoadMountE2E`).
- [x] 3.7 `scalafmtCheckAll`, `npm run build`, frontend static checks.
