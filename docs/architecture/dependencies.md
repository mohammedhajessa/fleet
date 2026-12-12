# Data, Dashboard and Android dependencies

## Database evidence and proposed boundaries

Use [diff sections](../patches/source-evidence.json) under `server/datastore/mysql/migrations/tables/` for the following 13 distinct custom IDs. Slot references include replacements. These are historical journal dependencies. Never install them as a new sequence.

| Slot | IDs in historical timestamp order | State and disposition |
|---|---|---|
| 01 | 20260916000000 | E/H device, enrollment token and command tables. Move provider and mode extensions out of host_mdm. |
| 01 | 20260917000000, 20260917175616, 20260921120000 | A apps → assignment target uniqueness → unavailable policy. Preserve host/team/global references. |
| 01 | 20260922000000, 20260922010000 | Package uniqueness and real version metadata. Resolve collisions before artifact import. |
| 01 | 20260928000000, 20260929000000 | M capabilities and N notifications. Preserve unknown evidence. Archive excluded records under restricted access. |
| 01 | 20261006000000 | R session UUID, active slot uniqueness and revocable digests. Invalidate live leases at restore. |
| 28, 26 | 20261013000000, 20261014000000, 20261015000000 | F audit precedes grants and requests by ID. Preserve grant and request UUIDs, status and expiry. |
| 45 | 20261101000000 | E/M assignment_to uniqueness. Report duplicate, missing and conflicting legacy mappings. |

Slot 26 also edits four earlier definitions (20260916000000, 20260917000000, and both September 22 definitions as listed above). Match digests and actual columns even where IDs agree. P35/P38/P40 require migration and deletion fixtures. See [table ownership](../database/database-architecture.md) for individual table names. Fleet alone owns hosts, teams, labels, native Android, software and activity in `fleet_core`. Separate grants, pools, runtime accounts, migration users and journals isolate `fleet_custom`. Map legacy profile JSON, schedules, exceptions, command history and artifacts explicitly. Redis cannot establish durable delivery.

### Required consistency tests TE, TH, TD and TR

1. Reserve enrollment operation and proposed UUID under a unique custom key. Lock token consumption and device binding transactionally. Resolve existing operations before duplicates. Reject conflicting identities. Do not equate assignment text with identity.
2. Serialize core lookup/create under a verified lock with primary reads. Persist numeric host ID plus UUID. Recover after uncertain commit by re-reading both sides. Quarantine ambiguous matches. A UUID index alone is insufficient.
3. Recheck reservation and host before activation. Commit protected credential binding, completion and pending dispatch together. Fail closed on partial writes. Require a reviewed lost-response strategy compatible with v151 and no plaintext credential logs. Reconcile stale operations, retries and orphan references without deleting shared hosts.
4. Revalidate host, team and generation on use. Fence single, bulk and automated deletion, revoke credentials, sessions and file grants, cancel stale commands and retain tombstones. Test missing events and a concurrent re-enrollment. A stale mapping cannot regain access.
5. Compare exact table and data journals, embedded SQL and schema fingerprints. Official Goose skips missing table IDs below 20261014132040 when out of order. Data floor zero disables that behavior. The [migration analysis](../database/migration-strategy.md) distinguishes 20 eligible lower IDs from the earlier 50 below-floor gap. Reject drift. Keep F1 backfills blocked.
6. Quiesce both writers and dispatch, capture a common recovery point across schemas, journals, APK objects, protected configuration and application revisions. Restore together in isolation. Verify hashes, references, counts, pending work, revocation and native behavior before reopening. Fence old workers. After incompatible writes require approved matched restore or forward repair. No unilateral schema rollback.

## Dashboard and authorization

Apply I2 checks independently of I6 visibility. Re-resolve the affected entity, team, device capability and requested action before mutation. Audit actor, action, scope, outcome and correlation ID without credentials, payloads or employee data. Preserve embedded assets, base path, session expiry and lazy loading.

| Input family and component | Operator contract under the [route inventory](api-contract-inventory.md) | Required behavior |
|---|---|---|
| 01/43/45/CF9 AndroidPanel, enroll-ota | enrollment_tokens, provision and device assignment | Validate bootstrap and receiver, render correct template after state selection, preserve MFA and native enrollment errors. |
| 04/45/50 HostDetailsPage, HostTableConfig, DpcCapabilities | devices/{host_id}, assignment and action routes | Scope before search, count, stable sorting and pagination. Recheck direct device actions. Preserve status on hidden passcode controls. |
| 39/41/46 SoftwareDpcAppsPage and DpcHostApps | apps, assignments, host apps and packages | Separate global catalog administration from host permissions. Preserve search and back navigation without licensed Library reliance. |
| 23/26/33 DpcServerConfig | config_updates settings, sign, send and host status | Verify authorized target, signed handoff and audit. No private material in frontend. |
| 24–26/49–51 ProfileForm and ProfileScheduleEditor | authorized profile targets, commands and kiosk status | Preserve per-device exceptions, actual verification, hidden starts and existing recovery. Test mixed provider teams. |
| 02–22/26 RemoteSession and FileExplorer 26–33 | remote_sessions, file_grant, file_request | Match grant, stop, refresh, control, status and scoped file paths. Reject expired, replayed or foreign credentials. |

## Fixed client and transport

Rechecked `fleet-old-resourse/.state/android-v1-validation/tmp/v4941-evidence/android-standalone-151-signed.apk`, 1,403,244 bytes, SHA-256 `15d614f2c4a16856e03e051857d7455a556e0ca0ae7993b007f1ab2bdaac72d2`. Preserve `com.fleet.dpc`, versionCode 151, receiver and experimental signer for tests. The [binary review](../android/dpc-v151-compatibility.md) documents a differing source fingerprint and the Assignment-To prompt. Literal Employee ID text, bounded fallback or a signer transition require separate Android approval and device evidence. [Production signing](../android/production-release.md) remains documentation only.

- E/C use v1 POST bootstrap and enroll, GET apk and the signed configuration link. Preserve mode, assignment_to, device_identifier, secret and URL. Verify restart after a dropped reply. Never infer signer continuity from versionCode.
- H/P/S use POST heartbeat and results with device identity and secret. Omitted inventory retains the previous section. Acknowledge hashes after commit. Preserve request_full, command_uuid, file results, error fields, read-back and schedule nonce, expiry and fallback. Test mixed success, malformed submissions, retries and terminal result deduplication.
- A uses authenticated GET catalog and app APK with device header and bearer secret. Match allowed assignment, range/resume and exact bytes.
- W uses same-origin POST `/remote/ws/wake/register` and GET `/remote/ws/wake` with scoped bearer lease and ready/wake frames. R uses device, viewer and control lanes. F uses files/device and files/viewer under the same prefix. Preserve required legacy query credentials with log redaction, origin binding, text correlation, binary framing, offsets and reconnect expiry. The independent Gateway transports data. Backend owns durable decisions.
- Freeze actual status codes, response bodies, retry timing, bounds and disconnect handling in sanitized selected-device fixtures before claiming parity. Missing OEM, installed signer, production topology and real outage measurements remain B-004/B-005/B-010.
