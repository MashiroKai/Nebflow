## ADDED Requirements

### Requirement: [E2EE-REQ-001] Zero-knowledge master password E2EE sync for LLM config and secrets
The system SHALL support account-level end-to-end encrypted synchronization for `llm.providers` (`llm_config` family) and `secrets/` credentials (`secrets` family) using an independent sync master password, client-side `PBKDF2WithHmacSHA256` (>= 600,000 iterations) KEK derivation, and wrapped 256-bit DEK so plaintext keys and secrets never leave the client.

#### Scenario: [E2EE-SCN-001] First-time sync setup and encrypted push
- **WHEN** the user enables cloud sync with a new master password
- **THEN** the client generates a random 256-bit DEK, wraps it with the KEK derived from the master password, uploads the wrapped key envelope and encrypted `llm_config` / `secrets` items, and keeps KEK/DEK in memory only

### Requirement: [E2EE-REQ-002] Secret scope isolation between account and device
Each secret metadata entry SHALL carry `scope` (`"account"` | `"device"`) with optional `deviceId` and `deviceName`, defaulting legacy entries to `"account"`. Pulling synced secrets SHALL apply `"account"` entries and `"device"` entries matching the local `deviceId`, and SHALL NOT overwrite or apply another device's device-scoped secrets.

#### Scenario: [E2EE-SCN-002] Device-scoped secret stays isolated from other devices
- **WHEN** device A syncs a secret marked `scope = "device"` and device B pulls account sync state
- **THEN** device B ignores device A's device-scoped secret while still syncing `scope = "account"` secrets
