# Unify the Ask handoff channel with the Bot handoff channel

## Why

Ask sessions had their own handoff stack beside the general Bot handoff: a dedicated tool
(`send_message_to_main_chat`), a dedicated wire encoding (`AskHandoffWire`), a dedicated
delivery primitive (`AskHandoffPort`) and a dedicated ack frame (`askHandoffAck`) that the
panel consumed. Every other identity had been on `HandoffToBotTool` /
`HandoffToBotPort` for months.

Two channels for one intent meant: two target models (ask carried a frozen
`mainSessionId`, the Bot channel resolves a Bot from the project binding), two frames the
panel had to understand, and two places to change whenever a handoff acquired a field. The
frozen `mainSessionId` was the worst of it: it pointed at the main chat session, so a project
whose work belongs to a dedicated Bot still had its asks hand everything to the general main
session — and the ask prompt had no way to know which Bot was meant.

## What changes

1. **Delete the Ask-only handoff stack.** `AskHandoffPort`, `AskHandoffWire`,
   `send_message_to_main_chat` (tool + registration + Ask-exclusive entry),
   `WsAskHandlers.handleAskHandoff` (the `askHandoff` inbound frame), `AskBinding.mainSessionId`
   and its refresh leg, and the `askHandoffAck` panel frame are removed. `message_record_search`
   (the only other tenant of the deleted `AskTools.scala`) moves to its own file unchanged.
2. **Route every handoff through the one channel.** `HandoffToBotPort` is installed by
   `WebSocketRoutes.installHandoffToBotFace` and is the only delivery primitive; `gitviz_handoff`
   stops writing its own envelope and delegates to `HandoffToBotTool.executeHandoff`.
3. **Target selection is Bot-bound**: explicit Bot id/name, else the project's 1:1 binding, else
   the user picks from the candidate list — the `default` Bot is never chosen implicitly. The
   `selection_required` state now travels in the same `handoffReceipt` frame the delivered state
   uses, and the existing idempotent `POST /api/sessions/<sid>/handoff/select` leg confirms a pick.
4. **The ask prompt knows where it lives.** The assembled context gains a project-identity
   section (project name + bound Bot names/intros + who decides the target), so the model routes
   by intent instead of guessing.

## Out of scope

- `askReply`, the `selection_required` + `/handoff/select` idempotency, the ask state payload
  (`projectName` / `boundBots`), the gitviz binding table and `HandoffToBotPort.install`
  semantics stay as they are.
- No change to how a Bot session itself receives and runs a handed-off task.
