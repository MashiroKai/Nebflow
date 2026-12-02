# Tasks — bu-watch-entry-viewer (支3)

## Engine

- [x] `AskHostLedger.pendingTakeoverId(browserSession)`: journal-replay read returning the oldest in-flight takeover request's correlationId for one browser session (terminal empty ∧ no late replies ∧ `takeoverSession(question)` match); fail-safe sync read under the journal lock
- [x] `BrowserWatchRow.pendingRequest: Option[String]` (default None; JSON null) + `of(mounted, sessions, pendingRequest = None)`; `watchRowIO` caller resolves per owned session, fail-soft to None

## Front-end

- [x] `browserTakeover.js`: mount refactored to two modes behind one skeleton — `mountBrowserWatch` (watch) / `mountBrowserTakeover` (takeover, unchanged behavior); watch mode connects `/ws/browser-watch`, never creates the input family (select/keyboard/textarea/pan/more/finish/menu/overlay), keeps 1–3x zoom, drives status row from snapshot (`takingOver` ⇄ 围观中, engine error frames never clobbered)
- [x] `browserWatch.js` viewer registration (`browser-watch`) + `fileViewers.js` registration + `canvas.js` `browser-watch` openWorkspaceItem glue (id `browser-watch:<agentSessionId>`, title `浏览器围观 · <agent 短名>`, idempotent focus, ticket required)
- [x] `split.css`: watch control row slot (status + bridge in one bottom-left surface, `.takeover-menu` 同位同形); `chat.css`: bridge/status face tokens only; locales zh-CN/en: `browserWatch.tabTitle/statusWatching/statusTakingOver/bridge/streamError`

## Tests

- [x] `AskHostToolsSpec.pendingTakeoverId`: in-flight surfaces by session, foreign session and display lines silent, terminal silences the bridge (hermetic temp dataRoot)
- [x] `ActiveAgentsEntrySpec`: pendingRequest default-absent (JSON null falsy) + in-flight correlationId frames through the row independently of the tri-state
- [x] `tests/bu-watchviewer.spec.mjs` (Playwright, static web + dual routeWebSocket): W1 watch anatomy (input family all absent, zoom pair + status present); W2 start{ticket} up / ready+frame down, img eats frame; W3+W4 bridge two-state (snapshot-driven visibility, zh-CN verbatim 「接入接管」), click ⇒ `browserTakeoverTicket` correlationId match, absence re-hides
