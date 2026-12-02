## ADDED Requirements

### Requirement: [BRE-REQ-001] Start/stop recording verbs with fail-fast encoder

The engine SHALL expose `browser_record_start` and `browser_record_stop` (trusted execution identity, plugin engine-tools whitelist). `browser_record_start` SHALL record the session's active tab via a dedicated CDP screencast subscription (JPEG frames, quality 60, max side 1280 — the takeover picture caps) and SHALL fail fast with an explicit error when no ffmpeg encoder is available (env `NEBFLOW_RECORDER_FFMPEG`, then Playwright browser cache, then PATH); it SHALL refuse a second concurrent recording on the same session.

#### Scenario: [BRE-SCN-001] Duplicate and encoder-less starts are refused honestly

- **WHEN** a recording is already active on the session, or no encoder can be resolved
- **THEN** the verb errors without touching the page or leaving any recording state; the error text names the remedy (stop first / set NEBFLOW_RECORDER_FFMPEG)

### Requirement: [BRE-REQ-002] Bounded capture

Frame storage SHALL be bounded: frames arrive only when the page paints, a per-session buffer (16 pending) exceeding its bound SHALL fail the recording explicitly, and reaching the 1200-frame cap SHALL stop the screencast stream internally with the receipt noting `capped=true`. Crash-leftover frame directories older than 1 hour SHALL be swept lazily at the next start.

#### Scenario: [BRE-SCN-002] Cap stops the stream and is reported

- **WHEN** the recorded page paints more than 1200 frames before stop
- **THEN** the stream stops at the cap, frames beyond it are not stored, and the stop receipt reports `capped=true` with the stored frame count

### Requirement: [BRE-REQ-003] WebM artifact via stand-evidence, no half-written leftovers

`browser_record_stop` SHALL stop and drain the stream, encode the captured frames to WebM (VP8) via ffmpeg (stdin image2pipe, 120s process budget), place the file in a stand-evidence batch (manifest-tracked, TTL-swept; failure also finishes the batch), return a receipt `{recording, frames, duration_ms, bytes, capped, note}`, and delete the intermediate frame directory on every path. Zero captured frames SHALL error (no empty video); a failed evidence copy SHALL keep the original at a reported path with a note.

#### Scenario: [BRE-SCN-003] Honest stop receipt and clean failure paths

- **WHEN** the stop encodes N captured frames successfully (or any failure happens mid-stop)
- **THEN** the receipt (or error) is truthful about frames/duration/bytes, the evidence copy path is reported, and no frame directory or .active batch remains

### Requirement: [BRE-REQ-004] Registration face unchanged in shape

The two verbs SHALL be registered only through the browser-use plugin engine-tools declaration (not builtins, not remoteable, requiring trusted execution identity); `BrowserVerbNames.All` (single point) grows 14→16 and plugin.json declares the same names.

#### Scenario: [BRE-SCN-004] Registry face consistent

- **WHEN** the tool registry and the plugin declaration are inspected
- **THEN** the two names appear in TOOL_MAP / ALL_TOOLS / engine whitelist with trusted-identity required and the verb face counts 16
