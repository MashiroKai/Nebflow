# Design — channel-file-card

## Decisions

- Preserve the pre-existing channel file transports: Feishu upload-file SDK leg and `file` message; WeChat sidecar `file_path` leg.
- Route all on-disk unknown artifacts through the original-file leg first; this includes `.md`, `.markdown`, `.html` and `.htm`, which were previously exclusively routed through long-shot conversion.
- Long-shot conversion remains an optional attachment after successful original delivery. A conversion/upload/send failure is logged but cannot substitute a text placeholder for a delivered original. Keep file-send oversize and refusal fallbacks.
- Apply the text filter only at the shared channel-specific outbound plain-text conversion entry called by the Feishu and WeChat bridges. Strip known full-card/explicit template markers; preserve unrelated double-brace text and surrounding line layout.
- Leave the console transcript, `MsgTokenRegistry`, `resolveForConsole`, and UI chip renderer on their existing paths.

## Boundaries

No live credentials, account configuration, relay, real channel network or production process are used by tests. Recording seams assert behavior offline. Real Feishu/WeChat delivery and author-visible results remain a post-upgrade manual check.
