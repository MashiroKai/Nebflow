## ADDED Requirements

### Requirement: [PIC-REQ-001] The identity read is started by the surface that shows it

A surface that renders the account identity readout SHALL start the identity read itself, and the read path SHALL be one: the self-probe that self-certifies with `relation_status === 'self'`. A surface that renders a reading it never started SHALL be treated as a defect, and the probe SHALL be idempotent and single-flight so that several mounted surfaces share one read.

#### Scenario: [PIC-SCN-001] The profile page reads the username it displays

- **WHEN** the personal profile page is built on a signed-in device whose account is resolvable
- **THEN** the username row is painted from the self-probe result and shows the account name, not the unknown reading
- **AND** opening the profile page starts that probe without the settings face being opened
- **AND** the page shows no editable control, because no write endpoint for identity exists

### Requirement: [PIC-REQ-002] The GitHub binding renders the login the server sent

A binding reading that the account service already returns SHALL be rendered by the surfaces that show it. The reading SHALL be labelled by provenance — the GitHub account name this device was enrolled with — and SHALL NOT be presented as a live authorisation.

#### Scenario: [PIC-SCN-002] GitHub renders a real login; an absent one is unknown

- **WHEN** the device readout carries a GitHub login for this account
- **THEN** both profile surfaces render that login as the GitHub binding
- **AND** when the readout carries no login, the row renders the unknown reading, never a fabricated login; any remaining GitHub gap sentence names this device's enrollment value as the source

### Requirement: [PIC-REQ-003] Google binding remains visible and shows the real reading or unknown

Both profile surfaces SHALL show the Google binding row, rendering the server's Logto binding reading when available and 「未知」 when unavailable, failed or timed out. Google explanatory copy SHALL NOT appear. The signed-out state produces no binding gap sentence. On 2026-11-21 the author said 「个人主页 解释性文字去掉 另外google的状态为什么没有显示」 and clarified 「谷歌绑定为什么没了？要也显示出来呀」. On 2026-11-26 the author reiterated 「然后个人主页我不是让优化过吗 包括google不显示的问题 怎么没改 是没合并吗」; the bounded fallback implements the accompanying nonblocking acceptance requirement.

#### Scenario: [PIC-SCN-003] Google binding is visible with a truthful reading

- **WHEN** a profile surface lists Google binding
- **THEN** the row is present on both surfaces and renders bound account, bound, unbound, or unknown according to the server reading
- **AND** failed, missing or timed-out readings render 「未知」 without a Google explanation paragraph
- **AND** the signed-out state produces no gap sentence

### Requirement: [PIC-REQ-004] The profile avatar opens the official website in a new tab

The personal profile's avatar SHALL be an entry to the official website. It SHALL open in a new tab with `rel="noopener noreferrer"`, SHALL NOT navigate the profile page away, and SHALL NOT displace any behaviour the avatar already had. The destination SHALL be derived from the injected website URL, never from a display-only placeholder.

#### Scenario: [PIC-SCN-004] The avatar carries the website entry

- **WHEN** the personal profile page is inspected
- **THEN** the avatar element is an anchor whose `href` is the official website origin, whose `target` is `_blank`, and whose `rel` carries both `noopener` and `noreferrer`
- **AND** geometry, classes and painting of the avatar are unchanged from the anchor-free form, and no second outbound anchor appears on the profile page

#### Scenario: [PIC-SCN-005] Activating the avatar leaves the profile page in place

- **WHEN** the user activates the avatar on the personal profile page
- **THEN** a new tab opens at the official website while the profile page stays where it was
- **AND** the profile page's own address is unchanged by the activation

### Requirement: [PIC-REQ-005] A binding reading states its chain and its boundary

A change that renders or refuses a binding reading SHALL state, in writing, where that reading comes from layer by layer, and SHALL name the layer that owns any reading it cannot reach. A binding it cannot read SHALL NOT be invented or guessed; unknown may be displayed without explanatory page copy under the author's 2026-11-21 direction 「个人主页 解释性文字去掉 另外google的状态为什么没有显示」.

#### Scenario: [PIC-SCN-006] The chain and the boundary are written down

- **WHEN** the delivered readings and the still-unknown ones are described
- **THEN** the writing names each field's source with file:line and says which layer owns the ones this client cannot read
- **AND** the unreadable binding's boundary (which service owns it, and why this client has no source) is stated rather than left implicit
