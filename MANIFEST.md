# Worktree Manifest — card-mobile-fit-20261212

- Branch: `fix/card-mobile-fit-20261212`
- Base: `1d202424a` (local `feat/base`), worktree `task-4637-e278df0a`
- Task: `C:\Users\admin\.stand\projects\_diag_card\TASK-card-mobile-fit.md` (author ruling: ① write-card spec + ② platform card shell together)
- Scope: phone-width card fit — writing spec for card authors, sandboxed-frame self-fit (native → `.nf-narrow` relief → zoom ≥ 0.8 → whole-card swipe + hint), regression gate. Payload protocol untouched.

## Modified / Added Files

### Platform (card shell — no payload protocol change)
- `src/main/resources/web/js/cardRegistry.js` (+240/−2): `buildFitScript(id)` — overflow probe (`#nf-wrap` visual right edge as boundary, clip/scroll ancestors skipped, self-clipping elements use box edge), `setNarrow(on)` → `.nf-narrow`, fit ladder (relief → zoom iterations ≤3 floor 0.8 → `overflow-x:auto` whole-card swipe, relief reverted on the scroll branch), `report()` → `{_nfCardWide,id}` on resize/load/fonts.ready/ResizeObserver/`_nfCardRemeasure`; srcdoc head `#nf-wrap{min-width:0;max-width:100%}` + on-demand `.nf-narrow :where(*){min-width:0}`; srcdoc tail appends the fit script; parent-page `_nfCardWide` → `.html-card-wrap.is-wide`; render appends `.html-card-wide-hint`; `buildHeightScript` exposes `window.__nfCardResend` / `window.__nfCardScanLayout` (the 2 replaced lines).
- `src/main/resources/web/css/chat.css` (+39): `.html-card-wrap{--card-wide-hint-h:26px}`, `.html-card-wide-hint{display:none}`, `.is-wide::after` right-edge fade, `.is-wide .html-card-wide-hint` reveal.
- `src/main/resources/web/js/locales/zh-CN.js` / `en.js` (+1 each): `card.wideHint` = `内容较宽 · 可左右滑动` / `Wide content · swipe sideways`.

### Write-card spec (author-facing, byte-identical in both places)
- `src/main/scala/nebflow/core/tools/CardTool.scala` (+10, `### Phone width is the hard constraint` section after the desktop-sizing guidance)
- `C:\Users\admin\.stand\card-design-prompt.md` (+10, same section, verbatim equal — 817 bytes each)

### Tests & Gate
- `tests/card-mobile-fit-probe.mjs` (new): single-source-of-truth fit probe (`probeCardFrame()`), run inside the card frame; boundary/clip rules documented in-file.
- `tests/card-mobile-fit.spec.mjs` (new): M1–M7 + M5e, 25 assertions — M1 real shell geometry, M2 native, M3 element-level scroll + hint text, M4 zoom, M5 rotation recompute, M5e desktop reset, M6 desktop zero-change, M7 corpus.
- `tests/fixtures/card-mobile-fit/`: `wide-table.html`, `phone-mockup.html` (400px fixed), `corpus-*.html` (author-data copies: bot / d11 / permcard / StandJSON / 020405).
- `scripts/run-checks.mjs` (+6): gate `card-mobile-fit` (frontend profile, 300 s).

## Verification

- `node tests/card-mobile-fit.spec.mjs`: **CARD MOBILE FIT: 25 pass / 0 fail**.
- Historical corpus sweep (149 cards, `C:\Users\admin\.stand\cards`, 393×852, real registry + real chat.css): unreachable overflow **baseline 10 → 0**; relief modes after = native 142 / whole-card swipe 5 / zoom 2 (k 0.923–0.975); `.is-wide` hint 38; pageerror 0.
- Desktop 1280 control: 3 cards show core-pixel diffs that reproduce identically baseline-vs-baseline (render jitter; after-vs-after = 0).
- `sbt -batch "testOnly *CardTool*"`: 8/8 passed.
- Static gates + `npm run build`: see the delivery report (same worktree).
- Pre-existing red outside this batch's files: `scalafmtCheckAll` flags `BotDefaultSlotMigration.scala` + `BotDefaultSlotMigrationSpec.scala` (introduced by `c81d84f57` on `feat/base`); the card specs `card-image-zoom` (47/55), `card-ticket-credential` (52/54), `card-persist-fe-search` (3/13), `cardwin-content-only` (22/23), `cardwin-local-direct` fail **identically on the unmodified baseline** (verified by stash-and-rerun).

## Evidence

- `D:\stand\stand\.stand\tmp\task-4637-e278df0a\evidence\` — `sweep-baseline-393x852.json`, `sweep-after-393x852.json`, `compare\` (before/after + diff composites), `compare-ctl\` (baseline-vs-baseline control), `phone-before|after\`, `desk-before|after*\`, `spec-shots\`.
- Process scripts: `sweep.mjs`, `diff.mjs`, `diffbox.mjs` (same dir).
