## Implementation

- [x] Remove the mobile profile edit-guidance hint (`.mf-me-hint`) and its CSS (`js/mobile/meFace.js`, `css/mobileLayer.css`).
- [x] Restore the Google binding row on the mobile profile page and the desktop face; it reads 未知 with no sentence (review reversal 2026-11-21; `js/mobile/meFace.js`, `js/settingsIdentity.js`). `getIdentityReadout()` keeps `google` (null until a source exists).
- [x] Narrow `bindingGapNote()` to the GitHub reading; delete the desktop official-site guidance sentence.
- [x] Remove dead code and locale keys (`websiteText`, `getProfileUrl`, `profileUrlText`, `profile.editOnWebsite`, `profile.googleUnavailable`). `settings.profileGoogle` is kept.
- [x] Update the affected specs: `tests/profile-multidevice.spec.mjs`, `tests/mobile-topbar.spec.mjs`, `tests/profile-complete.spec.mjs`, `tests/profile-settings-batch-acceptance.spec.mjs`.
- [x] Before/after screenshot and motion harness: `tests/profile-page-cleanup-shots.mjs` (baseline = `f2bee4fed` web tree via `git archive`; GIF = before → after).
- [x] Google truth path (server-side M2M read, `LogtoIdentityReader` + status `device.google`); see proposal "Truth path".
- [ ] Authorization follow-up: replace the all-scope M2M with a read-only M2M application stored in secrets. Owner: author.
- [x] `tests/profile-complete-shots.mjs`: rewritten, not retired. Its avatar-jump evidence is still valid; the after-state assertions follow the restored Google row. Default baseline moved from `HEAD` to `782630a20^` so "before" stays the pre-batch code.
