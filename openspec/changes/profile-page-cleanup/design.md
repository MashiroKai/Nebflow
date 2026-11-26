# Profile cleanup design

## Decision and provenance

The author's 2026-11-21 instruction 「个人主页 解释性文字去掉 另外google的状态为什么没有显示」 removes the two explanatory paragraphs. The same day's review 「谷歌绑定为什么没了？要也显示出来呀」 reverses the interim decision to hide Google. The 2026-11-26 request 「然后个人主页我不是让优化过吗 包括google不显示的问题 怎么没改 是没合并吗」 reconfirms the profile behavior. This change supersedes the former PIC-REQ-003 wording; the remaining profile-complete requirements remain in force.

## Data and fallback

The gateway reads Logto identities server-side, maps the Google binding to `status.device.google`, and the shared identity readout presents the actual bound account, bound, or unbound state. A missing, failed or timed-out reading is unknown, not invented. The optional lookup is bounded to 500 ms. Credentials are consumed only server-side; a dedicated read-only M2M remains a follow-up. Mobile and desktop share the same reading, keep the Google row and omit its explanatory copy. The separate GitHub gap sentence applies only when that reading is absent.

## Verification boundary

The browser tests use stubbed status responses and the server unit tests use fixtures. They do not prove the live account state or real upstream service behavior. The avatar website entry and read-only identity behavior are unchanged.
