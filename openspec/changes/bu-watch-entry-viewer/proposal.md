# BU watch entry · Viewer tab (支3)

## Change

The Canvas gains a read-only watch tab sharing the takeover viewer's surface in a second mode: `browser-watch:<agent会话id>` opens via the same `openWorkspaceItem` glue as the takeover tab (explicit click = explicit activation; repeat clicks focus the existing tab, one tab per agent). The watch face keeps the picture stage, a fact-line status row (围观中 ⇄ 接管中, snapshot-driven) and the 1–3x zoom pair; the ENTIRE input family is absent from the DOM — element-select, keyboard, text input, pan, finish, menu and the element overlay are never created in watch mode, and the mount connects to the read-only `/ws/browser-watch` (start {ticket}; the route rejects input/elements server-side). The 「接入接管」 bridge renders ONLY while an in-flight takeover request exists for the watched agent row: the snapshot's `browserWatch.pendingRequest` (correlationId, oldest-first) is the single reading, and clicking the bridge drives the existing `browserTakeoverTicket` chain with that correlationId.

## Engine reading (one field, one parser)

`BrowserWatchRow` gains `pendingRequest: Option[String]` (default None = legacy callers byte-identical; JSON null = frontend falsy contract). The caller resolves it per owned browser session through `AskHostLedger.pendingTakeoverId` — a journal-replay read that counts a request in-flight only when its terminal is empty and no late replies exist, and matches the session through the SAME single-point parser the admission gate uses (`AskHostTool.takeoverSession`). Fail-soft preserved: any read error keeps the whole block at None.

## Not done here

Panel row button (三态钮), watch-tab unread-dot on takeover start (A8/A9) and the idempotent-focus panel click (A3) are 支2. The takeover mode's behavior, layout and copy are untouched — the mount refactor branches per mode but the takeover path keeps its exact structure.
