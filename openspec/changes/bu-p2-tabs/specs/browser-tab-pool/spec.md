## ADDED Requirements

### Requirement: [BTP-REQ-001] Full-list protocol with stable tab ids

The engine SHALL expose `browser_tabs_list` (trusted execution identity, plugin engine-tools whitelist) returning every page target of the session's browser as `{tabId, url (query redacted), origin, title, active}`, sorted most-recently-used first. `tabId` SHALL be the browser target id, stable for the tab's lifetime, passed through verbatim.

#### Scenario: [BTP-SCN-001] List is a faithful, redacted projection

- **WHEN** a session's browser holds tabs and the verb is called
- **THEN** every tab appears exactly once with its stable tab id, its URL query redacted, and `active` marking only the session's attached tab

### Requirement: [BTP-REQ-002] Same-site reuse (structural one-tab-per-origin)

`browser_tabs_open` SHALL reuse a live tab whose origin equals the requested URL's origin (most recently used first) and navigate it; it SHALL NOT create a second pooled tab for an origin that already has one. Non-http(s) or unparseable URLs SHALL have no origin and never be reused.

#### Scenario: [BTP-SCN-002] Same-site consecutive opens reuse one tab

- **WHEN** `browser_tabs_open` is called twice for URLs of the same origin
- **THEN** the second call returns the same `tabId` with `reused=true`, and the browser holds exactly one pooled tab for that origin

### Requirement: [BTP-REQ-003] Pool cap, idle recycle, LRU eviction

Before creating a new tab the pool SHALL recycle tabs idle beyond 10 minutes first (unknown-recency tabs recycle first), then evict least-recently-used tabs so the total stays within `max_tabs` (env `NEBFLOW_BROWSER_MAX_TABS`, invalid values fall back to the default 4, clamped 1–8). Recycling runs lazily at open time only; listing stays read-only.

#### Scenario: [BTP-SCN-003] Over-cap open evicts before creating

- **WHEN** the pool holds `max_tabs` live tabs and a new origin is opened
- **THEN** enough oldest-used tabs are closed before creation so the pool never exceeds the cap, idle-expired tabs going first

### Requirement: [BTP-REQ-004] Pinned tab targeting (no cross-wiring)

`browser_tabs_open` SHALL attach the session's classic verbs to the exact target id of the reused or created tab; `browser_tabs_close` SHALL only close a tab whose id is in the session's current tab list. A missing tab id SHALL fail with an explicit error naming re-listing — never silently attach to another tab.

#### Scenario: [BTP-SCN-004] Stale or unknown tab id is refused

- **WHEN** a verb is given a tab id that is not in the session's current tab list
- **THEN** the verb errors and instructs calling `browser_tabs_list` again; no tab is closed and no other tab is attached

### Requirement: [BTP-REQ-005] Registration face unchanged in shape

The three verbs SHALL be registered only through the browser-use plugin engine-tools declaration (not builtins, not remoteable, requiring trusted execution identity); `BrowserVerbNames.All` (single point) grows 11→14 and plugin.json declares the same names.

#### Scenario: [BTP-SCN-005] Registry face consistent

- **WHEN** the tool registry and the plugin declaration are inspected
- **THEN** the three names appear in TOOL_MAP / ALL_TOOLS / engine whitelist with trusted-identity required, the verb face counts 14, and unmounted sessions still have no browser verb names
