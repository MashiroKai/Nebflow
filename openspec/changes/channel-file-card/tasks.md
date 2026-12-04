# Tasks — channel-file-card

- [x] Route all regular on-disk files through the original-file leg for both channels.
- [x] Remove the long-shot preview path; deliver original files only and retain retrieval-link text fallback on failed/oversize sends.
- [x] Strip full `{{msg:...}}` reference markers and explicit known sibling template markers only on channel outbound plain-text copies.
- [x] Add Feishu/WeChat outbound-text bridge tests, original-file tests, and negative controls.
- [x] Add console real-registry token resolution non-regression test; retain existing UI chip test suite unchanged.
- [x] Add mobile-console retrieval instructions and explicit reasons to file delivery failure notices; assert the refusal path.
- [ ] Pass both static and frontend `scripts/run-checks.mjs` profiles on the post-merge tree; resolve or obtain accepted handling for existing red gates.
- [ ] Run real Feishu validation after authorized host upgrade/restart; this batch found no verified author recipient (log candidate `stand.log:3819` is an outbound `oc_...` destination, not author inbound identity) and no Feishu credential `keyRef` in engine config; do not send until both are available.
- [x] WeChat live file-send attempt: not executed. Existing sidecar at `127.0.0.1:8787/healthz` was healthy but `state=idle`; engine config had no `socialChannels`/credential `keyRef`, so no authorized live send route was established. Do not inspect credential files; perform after merge/upgrade with a configured keyRef.
- [x] Remove long-shot preview and its social screenshot scripts; retain original-file-first delivery with retrieval-link text fallback when the original cannot be sent.
