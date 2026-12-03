# Tasks — channel-file-card

- [x] Route regular on-disk files, including long-shot-convertible extensions, through the original-file leg first for both channels.
- [x] Make long-shot a best-effort optional preview after original delivery; contain conversion/preview faults and log them.
- [x] Strip full `{{msg:...}}` reference markers and explicit known sibling template markers only on channel outbound plain-text copies.
- [x] Add Feishu/WeChat outbound-text bridge tests, file-first tests, preview-failure tests, and negative controls.
- [x] Add console real-registry token resolution non-regression test; retain existing UI chip test suite unchanged.
- [x] Run focused Scala suites and scalafmt checks; compare console resolver baseline red; record status of static/frontend gates.
- [ ] Pass both static and frontend `scripts/run-checks.mjs` profiles on the post-merge tree; resolve or obtain accepted handling for existing red gates.
- [ ] Run real Feishu and WeChat validation after authorized host upgrade/restart; do not use production credentials or restart during this batch.
