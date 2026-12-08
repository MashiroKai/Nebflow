# Tasks

- [x] Create isolated worktree and OpenSpec change
- [x] A: Update `SocialSearchScan.scala` (tail-probe latest ~2000-ID window, collect all hits, accurate `truncated`) and `FriendService.scala` (sort by recent activity before truncation)
- [x] B: Update `RecallEngine.scala` (`upsertOneSession` watermark-incremental by `MAX(ts)`, no schema changes) and `MemoryRecallDaemon.scala` (`notifySessionChanged` per-`sid` debounce/coalesce)
- [x] C: Update `tools/stand-messages` (skip corrupt `.ui.json` with one-time warning, exit 0), `AtomicJson.scala` + `SessionStore.scala` (`writeDurable` for `.ui.json`), and quarantine/recover the two corrupt `.ui.json` files under `~/.stand/sessions/`
- [x] Add/update unit tests (`SocialSearchScanSpec`, `RecallEngineSpec`, `test/stand-messages.test.js`) and run targeted regressions + 17k-message timing benchmark
- [ ] Merge into `feat/base` after green gates and clean up worktree
