## ADDED Requirements

### Requirement: [WPE-REQ-001] Tri-state watch button off the snapshot projection alone

A sub-agents panel row SHALL render a watch round button (globe semantic icon, row action zone before the restore button) IF AND ONLY IF the row's engine-projected `browserWatch` block is present with `available` truthy. With no live session the button SHALL be disabled and its tooltip SHALL render the `subagents.watchTipIdle` i18n value (zh-CN verbatim 「暂无活跃浏览器会话」); with a live session it SHALL be enabled; when `takingOver` is true it SHALL additionally carry the `.bg-watch-dot` status dot and the `subagents.watchTipTakingOver` tooltip (zh-CN verbatim 「接管中——围观画面照常可开」) and stay enabled. The frontend SHALL NOT derive any of the three faces from other row fields.

#### Scenario: [WPE-SCN-001] Unmounted rows have zero buttons; idle rows are disabled with the verbatim tooltip

- **WHEN** one row carries no `browserWatch` block and another carries `{available:true, session:false, takingOver:false}`
- **THEN** the unmounted row contains no `[data-bg-watch]` element at all
- **AND** the idle row has exactly one watch button, disabled, whose title equals the `subagents.watchTipIdle` i18n value (zh-CN verbatim 「暂无活跃浏览器会话」) and carries no `.bg-watch-dot`

#### Scenario: [WPE-SCN-002] Taking-over rows add the dot and the verbatim tooltip

- **WHEN** a row carries `{available:true, session:true, takingOver:true}`
- **THEN** its watch button is enabled, carries exactly one `.bg-watch-dot`, and its title equals the `subagents.watchTipTakingOver` i18n value (zh-CN verbatim 「接管中——围观画面照常可开」)

### Requirement: [WPE-REQ-002] Click = explicit intent → one ticket → one tab, idempotent

Clicking an enabled watch button SHALL send `{type:'browserWatchTicket', agentSessionId}` on the main connection; the `browserWatchTicketResult` receipt SHALL be consumed at a single module-level subscription that opens the watch tab through the existing canvas glue with id `browser-watch:<agentSessionId>` (one tab per agent; a repeat click SHALL focus the existing tab without creating a second one); an error receipt SHALL surface a toast and create no tab.

#### Scenario: [WPE-SCN-003] Ticket request, tab creation and idempotent re-click

- **WHEN** an enabled watch button is clicked and the engine answers `browserWatchTicketResult` with a ticket, then the button is clicked again
- **THEN** the main connection received `browserWatchTicket` with the row's `agentSessionId`
- **AND** exactly one canvas tab titled from the `browserWatch.tabTitle` i18n key exists with a mounted watch viewer
- **AND** after the re-click the tab count is unchanged (idempotent focus)

### Requirement: [WPE-REQ-003] Takeover start dots the non-active watch tab, never switches

When a snapshot merge flips a row's `browserWatch.takingOver` from false to true and a watch tab for that agent is present but NOT active, that tab SHALL receive the unread mark (canvas `markTabUnread` single point) without any tab switch; the active tab SHALL NOT receive the mark.

#### Scenario: [WPE-SCN-004] Flip marks the non-active tab only

- **WHEN** a watch tab is open but a different-canvas tab is active, and a following snapshot flips that row to `takingOver:true`
- **THEN** the watch tab carries `nf-unread`, exactly one tab in the document carries `nf-unread`, the active tab keeps the active class and the watch tab does not
