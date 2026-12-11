# Tasks — unify the Ask handoff channel

## 1. Delete the Ask-only stack

- [x] 1.1 Remove `object AskHandoffPort` from `AgentRuntimePort.scala`; document `HandoffToBotPort`
      as the only channel.
- [x] 1.2 `git rm` `core/ask/AskHandoffWire.scala`.
- [x] 1.3 `git rm` `core/tools/AskTools.scala`; move `MessageRecordSearchTool` into its own file
      (imports rewritten, behaviour unchanged).
- [x] 1.4 Drop `send_message_to_main_chat` from the ask face (`AskExclusiveTools`, registry).
- [x] 1.5 Remove `AskBinding.mainSessionId`, `refreshMainSession`, and ignore the legacy key on load.
- [x] 1.6 Remove `WsAskHandlers.handleAskHandoff` + the `askHandoff` inbound frame; the inbound Ask
      surface is three frames again.
- [x] 1.7 Rename `installAskHandoffFace` → `installHandoffToBotFace` and update the call site.
- [x] 1.8 Rewrite the refusal hint / audit comments / prompt persona to the Bot route.

## 2. Route everything through the one channel

- [x] 2.1 `GitVizHandoffTool` rewritten: git quad + notes + provenance + read-only disclaimer into
      `taskDetail`, delivery through `HandoffToBotTool.executeHandoff`, no own envelope.
- [x] 2.2 `selection_required` pushes a `handoffReceipt` frame (status + candidates) instead of
      returning text only.
- [x] 2.3 Ask panel consumes `handoffReceipt` only: delivered row ("已转交 <Bot> · 在它的会话里续聊")
      and candidate chips; `askHandoffAck` handling deleted; `mainSessionId` dropped from the ask
      state and the open/question payloads.

## 3. Project identity in the assembled prompt

- [x] 3.1 `AskContextAssembler`: `AskBoundBot` / `AskProjectIdentity` / `identityFrom` /
      `identitySection`; `promptFor` accepts the identity.
- [x] 3.2 `AskGatewayServices.projectIdentityFor(binding)` with warning-level degrade; both assembly
      legs pass it through.

## 4. Verification

- [x] 4.1 Delete the old spec, add `core/tools/AskHandoffChainSpec` (H1/H2/H3) and
      `core/ask/AskProjectIdentitySpec` (S1–S4); update `GitVizAskScopeSpec` (G4/G4b),
      `AskToolFaceSpec`, `AskWriteScopeSpec`, `AskGateSpec`, `DualModeToolFaceSpec`,
      `SpecRegressionGateSpec`.
- [x] 4.2 Update `tests/canvas-ask-dock.spec.mjs` (delivered / selection_required / idempotent pick),
      `tests/ask-scope-handoff-shots.mjs`, `tests/ask-dock-card-leg.spec.mjs`.
- [x] 4.3 `sbt Test/compile`, targeted `testOnly *Ask* *Handoff* *GitViz* *WebSocket*`, `scalafmtAll`.
- [x] 4.4 `npm run build`, `npm run check:static`, Playwright `canvas-ask-dock`.
- [x] 4.5 Sync `openspec` (this change + stale references in `ask-write-scope-engine-gate`,
      `spec-gate-slice1`, `enable-dispatcher-subagent`, `constraint-registry.json`).
- [x] 4.6 Whole-repo grep for the deleted names must be empty.
