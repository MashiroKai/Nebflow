# Report block visibility design

## Scope

Only the root session uses report blocks as the user-visible face. The actor stamps source identity using RootAgentIdentity, and downstream consumers must preserve the stamp through live and history paths. Window identity and session IDs are not root predicates. Non-root sessions retain their existing display, minus the two `<report>` markers on social channels (2026-12-05: a non-root flush shipped them literally into a WeChat bubble; the channel pass-through now strips only those two markers). Root social output is filtered by the bound emitting session identity; unknown identity must not be guessed. Internal handoffs and final results remain unfiltered.

## User face

Paired `<report>...</report>` blocks yield their trimmed bodies in order separated by blank lines. Empty and absent blocks produce no visible text; process content is folded into the existing tool badge. A turn without report blocks reuses the badge rather than adding a second badge. Quoted text, inline code and fenced code do not define blocks. Nested, stray or unclosed tags fail closed. Old `<output>` tags are ordinary text for root; no alias is proposed.

## Retired kill switch

`outputBlock.enabled` and its three-sided reader (`nebflow.shared.OutputBlockGate`, `OutputBlock.enabledFromConfig`, `web/js/featureFlags.js outputBlockEnabled`) are deleted, not merely defaulted off. No configuration state may produce a "gate off ⇒ full text" fallback. Surviving pins: `SleepPollStartupRuleSpec` (injection faces after the 2026-12-11 tier repair below), `NebulaPromptOutputStyleGateRetiredSpec` (writing the retired key changes the root prompt by zero bytes), `PromptSectionsSpec` (order-375/order-374 sections present regardless of config), `OutputBlockSpec` OB-G3 (channel verdicts are a pure function of text and root session).

## Parent face

Child reports are a separate nonterminal channel, independent of root identity. Intermediate report bodies go to the parent; blocking Subagent delivery queues to its next turn boundary, while asynchronous children use their normal nonterminal route. Progress is at-least-once with bounded correlation-ID deduplication and fail-open errors. Final text is delivered unchanged by the existing result channel; its report blocks must be structurally excluded from the progress channel. No terminal accounting changes.

## Open implementation risks

Source identity and report routing must be carried through all live, persistence, and social paths. Stable report IDs require recovery and redispatch coverage and must distinguish consecutive accepted messages. Real actor tests, visual evidence, and channel verification remain required. External executors and chain out-edge recipients need separate applicability analysis.

## Tier repair: background reclaim and visible-session parity (2026-12-11)

Author rulings: (1) review closed, hand the fix to the implementer; (2) temp and ask sessions get the discipline injected; (3) delegate process legs display in full.

The injection census is now decided by **who the message speaks to**, not by "the root is the only special session". Report-block discipline is a promise about the user-visible face, so it is injected exactly where a user reads the transcript: the root session (`PromptSections` order-375), temp sessions (`PromptSections` order-374, `condition = isTempSession && !isRootAgent`), and the ask prompts (`AskContextAssembler.promptFor`, `AskGitVizPrompt.build`). Every injection site quotes `Defaults.OutputBlockRule` verbatim from the single catalog constant; no site carries its own copy of the text. The two `PromptSections` conditions are mutually exclusive, so a session receives the constant at most once.

Background agents are not a user-visible face: their output is a handoff, and the discipline text says handoffs stay complete and unfiltered. The three background injections are therefore reclaimed — `DelegateTool.assembleBrief`, `NodeEngineContract.protocolFootnoteFor`, and `BlockingSubagent.promptWithRule` / `promptWithWorkerRule` no longer carry the line (the surrounding brief layout is unchanged: iron rule → plugin discovery → delivery landing → task). An instruction addressed to a background agent was a prompt-level leak, not a feature.

Reclaiming the background injection moves the process legs from "report-only" to "show what the child produced". `ChildReport.body` now decides by extraction verdict: a balanced non-empty block still ships only its bodies (a background agent that chooses to wrap keeps block semantics), an empty balanced pair still ships nothing, `NoBlocks` ships the whole trimmed message, and `Unbalanced` ships the marker-stripped text (a half-closed block must not erase a whole process leg, and a bare marker must never reach the user). The extractor stays `OutputBlock` — no second parser. The frontend faces are unchanged in behavior because they were already verdict-driven: a delegate popup bubble renders full text when no balanced pair exists, and the main chat keeps the filtered face for bot/temp sessions. The ask dialog gains the third visible-face leg: its single HTML landing point (`setMarkdownHtml` in `askDialog.js`) funnels text through the same `extractOutputInner` single implementation — balanced pair ⇒ body only, no pair ⇒ source text verbatim, streaming with an unclosed pair ⇒ nothing until it balances (matching `applyReplayFace`).

Residual risks. Temp injection reaches existing sessions only on the next lifecycle rebuild (systemStable is cached per turn), and ask prompts are cached per session until the next assembly, so both land on the next restart or reassembly — no per-turn reminder is added. The rewritten `SleepPollStartupRuleSpec` asserts absence on the three background faces; a future regression that re-adds the line there fails the spec rather than being silently tolerated.
