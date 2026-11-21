# Clean up the personal profile page: drop explanatory copy; Google row stays as unknown

## Why

On 2026-11-21 the author asked for two things on the personal profile (mobile and desktop):

1. Delete the two explanatory paragraphs under the account card (「解释性文字去掉」).
2. The Google binding row reads 未知. Either wire a real source, or — if no source exists on
   this side — hide the row.

Investigation (see `profile-complete` for the earlier readout work) found no readable source for
the Google binding on this client:

- `gateway/NeblinkRoutes.scala:290-300` — the device block of `/api/neblink/status` carries
  `githubLogin` but no Google field.
- `neblink/identity/NeblinkEnrollment.scala:169-174` — enrollment extracts only
  `githubUsername` from the id_token.
- The stored id_token claims (`aud, created_at, email, email_verified, exp, iat, iss, name,
  picture, preferred_username, sub, updated_at, username`) carry no `identities` or provider list.
- `gateway/AuthRoutes.scala` `beginPkceLogin` loses the provider identity across the OIDC round
  trip, so the provider used to sign in is not retained either.
- The upstream truth exists in the Logto Management API (`GET /api/users/<sub>`, `identities`
  lists both github and google), but it needs M2M credentials. The panel must not hold them.

First decision (作者裁定 b, 2026-11-21 早): hide the Google row.

Review reversal (作者复审 2026-11-21 17:25，逐字「谷歌绑定为什么没了？要也显示出来呀」):
the author wants the Google row shown. The row is restored in the same form as the GitHub row.
With no data source it reads 「未知」 and carries **no** explanatory sentence (the deletion of the
explanatory copy stands). The data gap is recorded as a known limitation, not a reason to hide the row.

## What Changes

- Mobile profile (`js/mobile/meFace.js`): the Google binding row is restored (reads 未知); the
  edit-guidance hint (`.mf-me-hint`) stays removed.
- Desktop profile face (`js/settingsIdentity.js`): the Google field is restored (reads 未知); the
  `profile.editOnWebsite` paragraph and the official-site guidance sentence stay removed.
- `getIdentityReadout()` keeps a `google` field (always `null` until a source exists) — the single
  point where the real value will be read once the account service exposes it.
- The gap sentence `bindingGapNote()` covers only the GitHub binding (the only binding the panel
  reads). The Google row carries no sentence.
- Dead code and locale keys removed: `websiteText`, `getProfileUrl`, `profileUrlText`,
  `.mf-me-hint` CSS, `profile.editOnWebsite`, `profile.googleUnavailable`. (`settings.profileGoogle`
  is kept — the Google row label is in use again.)
- The avatar website entry (`profile-complete` PIC-REQ-004) is untouched.

## Out of scope

- Any change to the website (mystand.space). The website-side requirement is recorded below.
- Any change to the gateway, enrollment, or the Logto configuration.

## Known limitation (真值通路注记)

The Google row shows 「未知」 until the data path below exists. The front end is ready: the row is
bound to `getIdentityReadout().google`, so once the readout returns a value the row shows it with no
further profile-page change.

## Website-side requirement (not done here)

To show the real Google binding, the account/status service must expose the social binding
state to the client, for example:

- a `google` field on `/api/neblink/status` (device block), populated from the Logto identities; or
- an Account API that lets the user token read its own `identities`.

Until one of these exists, the panel has no readable source and the Google row reads 「未知」.
