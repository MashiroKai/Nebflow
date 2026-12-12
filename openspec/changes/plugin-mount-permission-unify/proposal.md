# Proposal — one approval mechanism for plugin mounts

## Why

`stand plugin mount` (the agent-facing `POST /plugins/mount`) shipped its own approval leg beside the
tool permission card: it always raised a card regardless of the application safety mode (so the
author, running the startup default `auto-all`, kept getting asked), it had a private wait knob
(`--wait-secs`, default 240s, clamp 10–900) instead of the standard bounded wait, it destroyed the
hub slot with `CloseRequest` on timeout while the standard card survives as an answerable card, and
it assembled its own `askPermission` frame (hard-coded `dangerLevel: 1`, its own gate name).
The author's ruling (2026-12-12): *"这个插件加载改为跟权限卡一样，如果全部放行之后，就应该不弹卡，
然后处理逻辑也要和权限卡保持一致，包括超时等"*.

## What changes

`stand plugin mount` becomes one more caller of the existing tool-approval mechanism — same decision
function, same card frame, same bounded wait, same timeout withdrawal, same denial wording. In
`auto-all` the mount performs with **no card at all**.

## Scope

- `ToolReversibility.askReason` gains the session-action pseudo tool (`stand plugin mount`): `None`
  in `auto-all`, a named reason in `confirm-edits` / `auto-edits`.
- `PresenceRoutes.mountPluginIntoSession` / `mountAfterCard` / `mountApproved`: gate → standard card →
  `AgentCore.awaitPermissionDecisionBounded(permissionWaitTimeoutMs)` →
  `InteractionHub.markWaitTimedOut` (`TimeoutRequest`); the approved mount leg is shared by the
  no-card and the approved-by-card paths.
- `PermissionCardDetail.frame` is the single `askPermission` frame assembler for both the tool path
  and this one; `AgentCore.permissionWaitTimedOutMessage` is the single timeout wording.
- `chat.js` renders the standard escalation option on this card ("允许并切换到全部放行" → global
  `auto-all`), so one click makes later mounts card-free.
- `stand plugin mount --wait-secs` is deleted (one timeout, `NEBFLOW_PERMISSION_WAIT_TIMEOUT_SEC`).

## Non-goals

- No change to which plugins may be mounted (`SessionPluginMounts.guard`, dispatch policy, trust).
- No unmount, no new persistence; the ledger stays process-local and monotonic.
- `request_plugin_mount` keeps its meaning (a request record; it does not approve or mount).
