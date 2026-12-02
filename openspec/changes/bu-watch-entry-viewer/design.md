# Design — bu-watch-entry-viewer (支3)

Authoritative design: vault `bu-watch-entry-design__20261202_005700.md` §三（围观签两态）· §六（安全口径零改动）· §十一 支3（A4 前端半 + A5）。

## One viewer, two modes

The design's core shape is 共用同一查看器的两种模式, so the mount refactor keeps ONE skeleton (`mountBrowserViewer`) with mode branches: the takeover path keeps its exact structure (input family, `/ws/browser-takeover`, finish/event flow unchanged), watch mode creates only the picture stage + a fact-line status row + the zoom pair, connects to `/ws/browser-watch`, and NEVER instantiates the input family — 「DOM 里无此通道」 is enforced by construction, not by hiding. The bridge lives inside the status row (one bottom-left surface, `.takeover-menu` 同位同形), so it inherits the pane's control geometry instead of the circular `.canvas-ref-select` float slot (borrowing that family pinned the button into a 0×0 circle — probe-verified during gating).

## The pendingRequest reading

A push on the takeover-release path would re-create the reverse layering edge rejected in 支4, so the bridge reads the SNAPSHOT ROW: `BrowserWatchRow.pendingRequest` (correlationId, oldest-first). The ledger read (`AskHostLedger.pendingTakeoverId`) replays the journal under its lock and matches the session through `AskHostTool.takeoverSession` — the same single-point parser the admission gate uses, so bridge presence and admission can never disagree about what counts as "this session's request". Fail-soft stays intact (read error ⇒ block None ⇒ no bridge). The field is added to the 支1 projection as an ADDED requirement of THIS change's own capability (`takeover-watch-bridge`) rather than a MODIFIED delta on the engine change: the engine change is still active/unarchived and check-sdd forbids one requirement being associated to two changes; this note records that ruling.

## Not decided here

Panel button three-state, A8 dot and A9 unread-on-takeover-start are 支2; the chat-text marker card and Pop card are 支4/现状.
