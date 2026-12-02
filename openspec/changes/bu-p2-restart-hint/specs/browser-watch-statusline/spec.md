## ADDED Requirements

### Requirement: [RST-REQ-001] Abnormal close flips the status line to the honest restart gap

The watch/takeover viewer's socket SHALL have an `onclose` handler: a non-1000 close (engine restart kills the gateway — abrupt close, browser code 1006) SHALL flip the status line to the honest restart-gap copy — the watch tab via i18n `browserWatch.statusRestartGap`, the takeover tab via the takeover-flavored Chinese line — and SHALL hide the 「接入接管」 bridge (its pendingRequest reading is stale after a restart). The viewer SHALL NOT auto-reconnect.

#### Scenario: [RST-SCN-001] Watch tab abnormal close shows the gap copy and hides the bridge

- **WHEN** the watch tab is watching (status 围观中, bridge visible) and its socket closes with a non-1000 code
- **THEN** the status line shows `browserWatch.statusRestartGap` verbatim (zh-CN: 「画面断开：引擎重启，围观票与订阅已失效——请回面板重新打开围观」) and the bridge becomes hidden

#### Scenario: [RST-SCN-002] Takeover tab abnormal close shows takeover-flavored copy

- **WHEN** the takeover tab is mid-takeover (status 正在接管) and its socket closes with a non-1000 code
- **THEN** the status line shows 「画面断开：引擎重启，接管连接与归属已失效——请回面板重新发起接管」

### Requirement: [RST-REQ-002] The gap is a terminal fact — later snapshots must not overwrite it

After the gap flip, a `restartGap` flag SHALL guard the snapshot row writer (`applyRow`): an `activeAgents` snapshot arriving on the independent main websocket (e.g. with `takingOver:true`) SHALL NOT flip the status line back to 围观中/接管中.

#### Scenario: [RST-SCN-003] Post-gap snapshot is ignored by the status line

- **WHEN** the gap is showing and an activeAgents snapshot with `takingOver:true` arrives on the main websocket
- **THEN** the status line still shows the restart-gap copy

### Requirement: [RST-REQ-003] Normal closure must not masquerade as a restart gap

A clean close with code 1000 (the engine settles and the frame stream finishes naturally; the user disposing the pane also closes with 1000 after setting `closed`) SHALL NOT flip the gap copy — no false alarm on task completion.

#### Scenario: [RST-SCN-004] Settle-time normal close keeps the current status

- **WHEN** the takeover tab's socket closes cleanly with code 1000 while the status line shows 正在接管
- **THEN** the status line is unchanged (no restart-gap copy)
