# Tasks — channel-file-card

- [x] Route regular on-disk files, including long-shot-convertible extensions, through the original-file leg first for both channels.
- [x] Make long-shot a best-effort optional preview after original delivery; contain conversion/preview faults and log them.
- [x] Strip full `{{msg:...}}` reference markers and explicit known sibling template markers only on channel outbound plain-text copies.
- [x] Add Feishu/WeChat outbound-text bridge tests, file-first tests, preview-failure tests, and negative controls.
- [x] Add console real-registry token resolution non-regression test; retain existing UI chip test suite unchanged.
- [x] Add mobile-console retrieval instructions and explicit reasons to file delivery failure notices; assert the refusal path.
- [ ] Pass both static and frontend `scripts/run-checks.mjs` profiles on the post-merge tree; resolve or obtain accepted handling for existing red gates.
- [ ] Run real Feishu validation after authorized host upgrade/restart; this batch found no verified author recipient (log candidate `stand.log:3819` is an outbound `oc_...` destination, not author inbound identity) and no Feishu credential `keyRef` in engine config; do not send until both are available.
- [x] WeChat live file-send attempt: not executed. Existing sidecar at `127.0.0.1:8787/healthz` was healthy but `state=idle`; engine config had no `socialChannels`/credential `keyRef`, so no authorized live send route was established. Do not inspect credential files; perform after merge/upgrade with a configured keyRef.
- [x] Packaging review: `build.sbt` includes web `build/` resources optionally (lines 69–73), but no explicit mapping for `social-md-shot.mjs` / `social-html-shot.mjs` into assembly was found; Playwright is `provided` (lines 120–121). Recommendation: prefer disabling long-shot preview/failure fallback if original-file delivery is the priority; alternatively bundle scripts and required runtime and test resource discovery, with added distribution/runtime maintenance cost.
