# Design — one handoff channel

## D1 — Why deletion, not aliasing

The author's ruling (2026-12-12) was "delete the leg, do not keep a compatibility shim". A
shim would have needed a translation layer for the frozen `mainSessionId` target — exactly the
semantic that has to disappear (a project's work belongs to a Bot, not to the general main
chat). So the Ask stack is deleted outright and the remaining callers are pointed at the Bot
channel; the git history keeps the old implementation recoverable.

## D2 — The single delivery primitive

```
ask / gitviz_ask / bot / temp / main
      │  HandoffToBotTool.executeHandoff|executeHandoffByQuery   (only entry)
      ▼
HandoffToBotPort.deliver   ← installed once: WebSocketRoutes.installHandoffToBotFace
      ▼
target Bot session  +  handoffReceipt frame (tool-side, one place)
```

`HandoffToBotPort` stays a narrow port in `nebflow.core` (request record + `deliver`), so the
delivery leg remains swappable in tests and the gateway owns the only live implementation.
`GitVizHandoffTool` keeps its panel-specific work (git quad + notes + provenance + the
read-only disclaimer, which tells the receiving session it is the sole writer) and then calls
the same `executeHandoff`; it no longer builds a wire envelope of its own.

## D3 — Target resolution order and the "never default" rule

Resolution is: explicit `targetBotId`/`targetBotName` → project binding when it yields exactly
one Bot → candidate list (`selection_required`). Zero bindings return *all* Bots as candidates
including `default`; the `default` Bot is never picked silently, because "default" means
"the Bot that answers when nobody chose", not "the Bot that executes this task". Multiple
bindings likewise return just those bindings as candidates.

The candidate payload rides the same `handoffReceipt` frame (`receipt.status =
"selection_required"`, `receipt.availableBots`). The pick is confirmed through the pre-existing
idempotent `POST /api/sessions/<sid>/handoff/select`, so a double tap cannot double-deliver.

## D4 — Removing `mainSessionId` without a migration

`AskBinding.mainSessionId` was persisted in `index.json`. Readers now ignore the key: an old
index loads with no error and the field is simply not written back on the next persist. The
authority for "where did this ask come from / where does its answer go" is the ask session id
itself (`replyTo` in the receipt, `sourceSessionId` in the request), which was already present
and never depended on `mainSessionId`.

## D5 — Project identity in the assembled prompt

`AskGatewayServices.projectIdentityFor(binding)` resolves the project and its bound Bots
through `AskSessions.resolveProjectBotsForFile` and `AskContextAssembler.identitySection`
renders one section: project name, each bound Bot's name/id/intro, the handoff instruction
(`HandoffToBot` / `SendMessage(to="bot:...")`), and the rule that 0 or many bindings are the
user's choice, not a guess. Resolution failure degrades to "no identity section" with a warning
— an ask must never fail to assemble because the catalog could not be read.

## D6 — Test surface

Red-first specs drive the new behaviour: `AskHandoffChainSpec` (tools) for the delivery chain,
`GitVizAskScopeSpec` G4/G4b for the panel exit and its identity gate, `AskProjectIdentitySpec`
for the prompt section, plus the existing face/gate specs updated to the shrunken face, and
`tests/canvas-ask-dock.spec.mjs` for the panel states (delivered row, candidate chips,
idempotent pick). Cleanup in these specs is attached to the effect (`guarantee`), never to a
`try/finally` around an `IO` value — a `finally` there runs before the effect does and clears
the port the test just installed.
