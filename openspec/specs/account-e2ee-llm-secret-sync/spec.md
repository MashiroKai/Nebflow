# Account Managed LLM & Secret Sync

## Purpose

Provide passwordless, automatic silent account-level synchronization of `llm.providers` and `secrets/` across devices using server-managed encryption at rest (`mode: "managed"`) with strict per-device secret scope isolation.

## Requirements

### Requirement: [E2EE-REQ-001] Passwordless managed account sync for LLM config and secrets

System SHALL automatically synchronize `llm.providers` (`llm_config`) and `secrets/` (`secrets`) across devices using `mode: "managed"` over `/api/v1/account/sync` with existing Bearer session auth and zero master password. Client SHALL auto pull-and-merge on login, debounce-push local changes without sync UI, and rely on server-side static AES-GCM encryption at rest without logging plaintext payloads.

#### Scenario: [E2EE-SCN-001] Managed mode protocol roundtrip and silent two-device sync
GIVEN two devices A and B authenticated under the same account without a sync master password WHEN device A saves `llm.providers` and an account-scoped secret and device B triggers login sync THEN `CloudSyncCodec` encodes `mode="managed"` payloads to `/api/v1/account/sync` and device B receives the provider config and account-scoped secret silently.

#### Scenario: [E2EE-SCN-003] Debounced background push without echo
GIVEN rapid consecutive local secret writes on device A WHEN `AccountCloudSyncService` schedules background push with debounce THEN burst writes coalesce into a single remote `syncPush` without echo pushes during pull writes.

#### Scenario: [E2EE-SCN-004] Deterministic LWW conflict resolution with bounded history
GIVEN a local item and a remote item with an older rank (`updatedAt`, `deviceId`, `idem`) WHEN `syncNow` merges the pulled item THEN the deterministic winner is preserved and the losing version is recorded in entry `history` capped at 8.

### Requirement: [E2EE-REQ-002] Secret device scope isolation and backward compatibility

Secrets metadata SHALL carry `scope` (`"account"` or `"device"`), `deviceId`, and `deviceName`, with legacy `secrets-meta.json` entries without `scope` defaulting to `"account"`. Pull and tombstone collection MUST apply only `account` entries and `device` entries matching the local `deviceId`, never overwriting or deleting another device's device-scoped secrets.

#### Scenario: [E2EE-SCN-002] Cross-device secret scope isolation
GIVEN device A creates a device-scoped secret and an account-scoped secret WHEN both devices sync via `/api/v1/account/sync` THEN device B receives the account-scoped secret and MUST NOT materialize device A's device-scoped secret, and vice versa.

#### Scenario: [E2EE-SCN-005] Legacy secrets-meta backward compatibility and scope metadata roundtrip
GIVEN a v2 `secrets-meta.json` entry omitting `scope` and a secret updated via `setMetadata` with `scope="device"` WHEN `SecretsCatalog` loads and `SecretsStore` lists entries THEN the legacy entry defaults to `scope="account"` with `deviceId=None` and the device-scoped entry preserves its `deviceId` and `deviceName`.
