# Integration design

**Proposed** — [ADR-001](../adr/ADR-001.md), [ADR-007](../adr/ADR-007.md), [ADR-009](../adr/ADR-009.md). The [API inventory](api-contract-inventory.md) preserves device/portal routes; internal operations below are proposed contracts, not existing Fleet methods.

## Fleet Core integration

```mermaid
flowchart LR
  Start["Fleet startup and root mux"] --> A["Custom application composition"]
  Start --> U["Official Fleet services and Android Enterprise"]
  A --> R["Authorized JSON routes and DPC transport bindings"]
  A --> L["Fleet lifecycle and identity adapters"]
  L --> U
  A --> C["Custom modules with separate pools"]
```

**Provider coexistence.** Classify by authoritative Fleet provider data plus the validated DPC mapping; never by Android platform alone or a caller-provided mode. DPC and AMAPI cannot silently take ownership of each other's host or credentials. Fleet is authoritative for host and organizational scope; the DPC registration is authoritative for its expected mode and credential state. Native enroll/Pub/Sub/zero-touch/default-policy path remains enabled per official configuration and entitlement. Scope custom projection and outbound profile/app/device operations to the resolved DPC mapping. Retain DPC policy inputs/status independent of native profiles; adapt allowed targeting reads and editor entry points so native passcode/tooling are not changed.

**Monitoring.** Derive connectivity from the server's receipt time for the last accepted heartbeat, preserving the legacy three-minute freshness window unless changed with approval. Use **Unknown** if there is no trustworthy report, **Offline** when a previously seen device's report passes that window, and **Online** when it is fresh. Native host filters, pagination and counts use the same permission-scoped Custom connectivity snapshot as the list response; details and Android Agent use the same status rules. Unknown Custom DPC hosts have their own filter and summary count. Native providers continue to use Fleet's existing liveness rules. Show **Owner Role Lost** only on a fresh, explicit loss observation for the expected owner mode. Show last seen, expected mode, and last observed owner state with its timestamp; an omitted or stale owner field cannot establish loss. Track Gateway readiness, command backlog and processing errors separately from device connectivity.

## Android DPC enrollment

```mermaid
sequenceDiagram
  actor U as Operator or user
  participant D as Existing v151 APK
  participant A as Android module
  participant F as Fleet identity adapter
  U->>A: Authorized enrollment preparation
  A-->>U: Provisioning payload and approved APK reference
  U->>D: Android provisioning or existing direct flow
  D->>A: Bootstrap or enroll with existing fields
  A->>A: Reserve token and operation idempotently
  A->>F: Resolve or provision same host identity
  F-->>A: Stable numeric ID and UUID
  A->>A: Commit mapping and activate credential
  A-->>D: Existing response, only after durable activation
```

Scope every call to current team/host and generation. On timeout, resolve the same operation before retrying. Reject cross-provider conflicts; do not auto-re-enroll. [Enrollment consistency](../database/database-architecture.md) covers provisional recovery.

**Authorized transfer (P4-03 lab candidate).** The native Fleet ID and filter transfer routes check source and destination. The adapter additionally authorizes any differing prior Custom scope, then reconciles after native transfer and audit success. It checks the current primary Fleet host's UUID, DPC provider and destination before atomically updating Custom team and generation. A disagreement remains fenced. If a transfer was interrupted, an authorized retry by explicit host ID can finish it without credential reissue. A source-team filter may no longer select already moved hosts. Team deletion and out-of-band scope changes are not covered by this hook; they do not authorize silent reconciliation.

## Heartbeat and command delivery

Historical field mapping checkpoint (read-only, `f71cb963`, not an implemented contract):

| Report | Historical projection |
|---|---|
| `hardware_info` | `syncFleetHost` mapped device name to hostname/computer name, and manufacturer, model, serial and CPU type to native host details. The typed DTO did not consume additional v152 keys such as CPU count, board and brand. |
| `os_info` | Android release and patch format the version; fingerprint maps to build, kernel to the operating-system record, RAM parses as bytes, and available/total storage map to GiB plus available percent. Historical network normalization drops unavailable MAC placeholders; public IP comes from Fleet's request context rather than a device assertion. |
| Android vitals | Manufacturer, API level, patch level, kernel, bootloader, update state, encryption, posture/details, IMEI/MEID and per-SIM telephony; ADB, passcode and Play Protect use optional booleans. Missing values are not false. Passcode uses `is_device_secure` only if `passcode_protected` is absent. |
| `app_inventory` | Reported packages feed observed `android_apps` software with package ID, display name (package name fallback) and version. This is not the assigned APK catalog. |
| Liveness and management | The historical sync updates both host detail time and `host_seen_times`. Fresh receipt is distinct from a fresh owner observation. `ownershipCapabilities` sets the observation marker on the server, not from client input. Expected management mode and Assignment-To come from enrollment. |

The v152 delta envelope acknowledges only `hardware_info`, `os_info` and `app_inventory`. Retain sections omitted with a matching acknowledged baseline; request a full report on mismatch without fabricating a baseline. Live capabilities are separate. Complete Dashboard and patch lineage comparison before treating this checkpoint as a complete field inventory.

```mermaid
sequenceDiagram
  participant B as Authorized Fleet operation
  participant A as Android module
  participant M as Custom DB
  participant G as Gateway
  participant D as DPC v151
  B->>A: Issue scoped command
  A->>M: Commit command UUID and wake intent
  A-->>G: Coalesced hint after commit
  G-->>D: Wake hint, if connected
  D->>A: Authenticated heartbeat with observed state
  A->>M: Read pending work and persist eligible receipt
  A-->>D: Existing command and file envelopes
  D->>A: Existing results with command UUID
  A->>M: Apply result once, enqueue projection if needed
  A-->>D: Compatible result acknowledgement
```

Use durable **pending → offered → succeeded/failed** with an optional retry/re-offer window; **expired/cancelled/superseded** stop new offering. Wire maps onto existing pending/acknowledged/error contract. Version each desired policy/app state. A delivery attempt is not proof of execution, and single-active-command rules apply where effects are exclusive. Record operation/create dedupe keys, per-generation result dedupe, attempts, TTL/deadline, audit actor and causation. Retry only classes with known safe reapplication; quarantine ambiguous device side effects rather than repeatedly offering a destructive command. Late/duplicate responses should return the compatible acknowledgement without repeating side effects or elevating authority. Reconcile from full inventory or policy read-back where supported. Explicitly test process death after effect before response; v151 does not provide universal exactly-once execution.

### Signed Custom DPC requests

The P4-04 server candidate accepts a single `dpc` RFC 9421 signature for JSON heartbeat and command results over TLS. The P-256 profile signs method, authority, path, query, content type and RFC 9530 `Content-Digest` of the exact request bytes. The key identifier is the lowercase SHA-256 fingerprint of the DER SubjectPublicKeyInfo. `created`, `expires` and a base64url 128-bit nonce are signed; the lifetime is at most 90 seconds and future creation skew is limited to 30 seconds. Signed requests contain no legacy credential fields. The verifier uses Fleet's existing pinned `httpsig-go` library with the narrower Custom DPC profile and a separate key store.

The Android client uses a committed signing binding to select an Android Keystore alias and verify its public fingerprint. It signs each heartbeat and result with a fresh nonce and a 60-second lifetime. The bounded HTTP client sends the same bytes it digested and retains normal TLS and hostname validation with redirects disabled. A missing or mismatched key stops signed reporting; the legacy secret accessor is disabled while a signing binding is present. Reporting itself never creates, substitutes, or activates a key.

Custom migrations 007/008 store active/revoked key metadata and one-time nonces. MySQL commits the nonce before either schema can see business effects; the report/result transaction then checks that the key and binding generation are still current. Replay cleanup deletes only expired receipts beyond a five-minute margin, in indexed batches. On a committed receipt followed by failure, retry the same business operation with a fresh signature and nonce. A restore that removes key history or expiration records requires separate trust reconciliation before serving traffic. No client-supplied key is enrolled by a heartbeat.

The supervised activation fixture uses Custom migration 009. A trusted approval callback supplies the independently verified fingerprint, authorized operator, and existing host binding. A five-minute grant and fresh challenge are returned once and stored as digests, scoped to that reservation generation. The completion request signs the grant, challenge and public key with the existing HTTP signature profile. Custom locks the enrollment and atomically consumes the grant, binds the approved first key as `supervised_limited`, and clears the old digest. It preserves the host ID, UUID, team, assignment and pending commands. If the reply is lost, a new signed heartbeat can confirm the binding; completion cannot be used twice. The fixture does not establish hardware attestation, trusted initial enrollment or routine key rotation. The retained Fleet adapter does not enable the supervised policy.

The pending trusted enrollment path uses the same grant and the existing enrollment token and reservation tables. The policy supplies approved device, team, assignment, management mode and key fingerprint. Preparation reserves the token's only use without creating a native host. The token cannot be redeemed through legacy enrollment. Completion requires the signed, unexpired challenge and approved key before calling native host creation. After the native association is recorded, Custom commits the reservation, token use, outbox, grant consumption and first key together. An interruption after recording the native association leaves the reservation pending and a valid retry reuses it; a Core-only insertion without a proven association remains fenced. If a completion reply is lost after commit, a fresh signed heartbeat confirms activation. Reapproval of the same identity and key can renew an expired pending grant without changing the reserved UUID. This path remains opt-in and does not provide production attestation or Android provisioning by itself.

On an unenrolled Android Device Owner or Profile Owner, the approved-key setup persists the Keystore alias before key generation and the fingerprint before showing it for independent verification. Before sending the one-time grant, it saves the Fleet HTTPS origin, mode, alias, fingerprint and reserved host UUID. The authorization and challenge stay in memory. A successful response must match the saved UUID, mode and key. If the reply is lost, reopening the app checks that binding through signed `/trusted_enrollment/confirm`, which does not report inventory or dispatch commands. A matching confirmation commits the enrollment and clears the pending record in the same preference edit. If Fleet has not committed yet, the device stays pending and can be given the same unexpired approval or a newly issued approval for the same reservation.

Incident recovery uses a separate approval policy and Custom migration 010. When an independently authorized operator approves a replacement fingerprint for the verified host, Fleet records the actor, scope, previous key version and one-time grant digests in the transaction that removes legacy access and marks the active signing key revoked. If completion fails or the grant expires, the old credential stays retired. Completion signs the challenge with the approved replacement key; consuming the grant and inserting the next key version share one transaction. Signed confirmation can recover a lost successful reply without inventory or command side effects. Existing enrollment, native host and pending commands are preserved. Recovery records fence older credentials if the credential rows alone are restored; a backup that predates the recovery requires independently preserved revocation evidence and reconciliation before service resumes.

The embedded lab policy reads a separately published decision from `FLEET_DPC_LAB_RECOVERY_APPROVAL`, pinned by `FLEET_DPC_LAB_RECOVERY_APPROVAL_SHA256` at startup. The version-1 JSON decision specifies `trust: supervised_limited`, `host_id`, `host_uuid`, `team_id`, `generation`, `actor_id`, `enrollment_id`, `management_mode`, `previous_key_version`, `replacement_key_id` (SHA-256 of SPKI), `issued_at` and `expires_at`. The trusted operator verifies the actual device and key before publication; only the named authenticated Fleet actor with native host-write authority may request the grant, within a maximum five-minute decision window. Fleet checks the live enrollment and key version under lock and refuses reuse of a decision that predates a committed approval of that credential version. Attested credentials cannot be replaced by this limited-trust path. The file authorizes issuance, while the device's short-lived grant and actual proof remain separate. The retained instance has no enabled lab decision; the fixture does not establish hardware attestation or the physical trust exception.

For live lab issuance, configure `FLEET_DPC_LAB_RECOVERY_APPROVAL_PIN_FILE` in place of the fixed SHA-256 setting. The operator publishes the decision and its SHA-256 (hex, optional trailing newline) to paths mounted read-only and outside the restore set. Fleet reads both at each authenticated approval; missing or partially refreshed pairs refuse issuance. Use directory mounts so atomic file replacement is visible inside the running container. The approved grant and existing proof endpoints use MySQL independently of file refresh. Routine rotation and incident revocation commit in MySQL during normal operation; neither needs a restart. The independent startup record must still be refreshed for a later guarded startup after those transitions.

On an already enrolled Device Owner or Profile Owner, **Recover reporting key** prepares a replacement without altering the registration. The operator verifies the displayed existing Fleet address, local enrollment identifier and replacement fingerprint before distributing the independent one-time approval. Before proof is sent, the device saves the in-progress binding and pauses old reporting. The request signs the reserved host UUID, stored enrollment identifier and mode; the handler checks these against the approved existing registration before consuming the grant. If the completion reply is lost, the app checks the same binding with the replacement key and no grant. A matching receipt changes only the local reporting credential, preserving the existing enrollment, endpoints and policy. Endpoint handoff is deferred while key recovery is awaiting confirmation.

Routine **Rotate reporting key** is a separate operation. With `FLEET_DPC_ENABLE_KEY_ROTATION=true` after Custom migration 012, the current supervised-limited key signs a request for the replacement fingerprint. Fleet issues a five-minute, single-use grant bound to the operation, generation and both keys. The replacement key signs completion. One Custom transaction consumes the grant, retires the old key and activates the next version. The completed rotation record also fences old credential rows if those rows alone are restored. An attested binding needs independent replacement attestation; routine rotation does not transfer attested trust.

Android stores the replacement alias, fingerprint and scope before submitting proof. The grant remains in memory. After an interrupted reply, Android first checks the replacement key against the existing Fleet binding; if the commit succeeded, it promotes the confirmed key without the old key or grant. If the replacement is still unknown, the current key can renew the grant for the same replacement. Pending rotation pauses endpoint changes once proof submission is possible. There is no automatic rotation schedule; suspected compromise still requires supervised recovery, and a complete restore still requires independently retained revocation evidence.

The disposable full-Custom restore test takes a pre-recovery MySQL dump and retains completed revocation records separately from that dump. The test gates the restored HTTPS listener on an independently held checkpoint checksum and exact restored host ID, UUID, team, generation and enrollment operation. It reapplies the consumed history and revokes the restored legacy digest or old key in one transaction. Reapplying the same evidence is idempotent. Missing, altered or incompatible evidence leaves the listener down. This exercise covers the Custom credential boundary; it assumes trusted custody of a known complete post-recovery checkpoint, imports no replacement keys, and does not qualify a matched Fleet Core/Custom or production restore.

The paired Fleet Core/Custom fixture takes one quiesced MySQL snapshot of both schemas and restores it to a second database server. Its checkpoint binds two completed recoveries, an approved but uncompleted recovery, and two successive rotations on one enrollment to the paired dump digest. Before starting the restored Fleet listener, the gate compares the checkpoint's stored witness against a current source record mounted read-only from outside the restore set. That protected record pins the dump, checkpoint digest, latest key version and fingerprint. The fixture then requires a contiguous rotation history with matching predecessor fingerprints and revocation timestamps. It verifies native Android and Custom enrollment scope and reconciles the checkpoint in one transaction. The intermediate key is already retired when imported, and the uncompleted approval keeps its original expiry and unconsumed state without activating a replacement. The fixture models rollback of the database, checkpoint and stored witness while the operator still controls the current record outside the target. Operational custody and the retained-instance start gate are still required.

The embedded `fleet serve` path can independently require the Custom revocation state before opening the listener. Set `FLEET_DPC_REVOCATION_RECORD` to a protected read-only file and `FLEET_DPC_REVOCATION_RECORD_SHA256` to the SHA-256 of that file from trusted startup configuration outside the restore set. The file is `v1:<hex state digest>` followed by a newline. Publish it from the quiesced authoritative source using `RevocationStateDigest`: one read-only consistent MySQL snapshot covers incident approvals (including uncompleted ones), committed rotations and the associated credential and enrollment state. Fleet checks the file pin and requires the reconciled Custom database to match; startup performs no reconciliation writes. Missing or partial configuration in guarded mode, a stale file, or mismatched database state prevents the HTTP/TLS listener from starting. Leaving both settings unset preserves the existing unguarded startup path. An operator must control publication and the pinned current digest across subsequent credential changes; this check does not provide operational custody or replace the paired-restore procedure.

The disposable Compose rehearsal uses a publisher with `SELECT` on the five Custom tables needed for the digest. With Fleet stopped, the operator writes a new record under its digest, then atomically replaces the separate startup settings that select the file and its pin. Fleet mounts only the record directory, read-only. After a credential transition, a start of the existing Fleet container still uses the original environment, even if the operator settings have been refreshed. Recreating only the Fleet service applies the new settings; its next ordinary restart should use the same current pin. Keep the externally controlled settings outside the database restore set and issue them only from the quiesced authoritative state.

### Signed endpoint relocation

The operator can deliver a `fleetdpc://config/update` link independently of the old server. Android verifies the pinned configuration-signing key and requires the signed payload to name this enrollment and carry a valid issuance time, expiry and nonce. It then uses the existing reporting key to sign `POST /api/v1/fleet/android_dpc/binding/verify` at the candidate HTTPS address. Fleet checks the current Custom enrollment and key against the native host binding and returns its UUID, key fingerprint and management mode. The probe consumes its request nonce but does not update liveness, project inventory, or retrieve commands.

Android verifies the receipt, then writes the endpoint and replay guards in a single preference commit. Failed TLS validation, a rejected or mismatched binding, an intervening recovery or endpoint change, and a failed commit preserve the existing configuration. The destination must already hold the authoritative Core and Custom binding. The offline link changes an address; it does not restore databases or authorize a new key.

For online delivery, an operator with Fleet configuration-write and target host-write authority submits a pre-signed `{payload,sig}` envelope as a `config_update` through `/api/v1/fleet/android_dpc/commands`. The Fleet runtime uses `FLEET_DPC_CONFIG_UPDATE_PUBLIC_KEY` (the same base64url public SPKI format pinned by the APK), with no access to the private signer. An absent or invalid key disables new issuance. Fleet validates the signature, enrollment scope, TLS destination and expiry. It commits the command and Wake intent together when Wake is enabled, coalesces identical submissions, and refuses a different relocation while one is pending.

The Android command path uses the same verification and probe as the offline path. It records the exact command and envelope with the address change. If the result is lost, the destination can redeliver the pending command and the device can acknowledge it without repeating the relocation. This depends on both addresses resolving to the same authoritative command and binding state; neither address grants a new enrollment on its own.

## Wake-channel failure recovery

```mermaid
flowchart TD
  H["Connected: jittered heartbeat and work-triggered drain"] -->|Socket or lease lost| D["Disconnection: fetch eligible work over HTTPS"]
  D --> R["Retry wake registration with jitter and backoff"]
  R -->|Authenticated ready and pending work fetch| H
  R -->|Still disconnected| D
  D --> V["Current v151 source: idle 5 to 6 second polls while unhealthy"]
  D --> T["Target: bounded catch-up, then normal idle pace; fast only with work"]
```

- In the inspected source: healthy idle 60–72 seconds; inventory interval measured from successful acknowledged full report at 900 seconds, with jittered initial phase; local checks every five seconds and a roughly two-second post-work drain. Unhealthy socket uses `minOf(5, configuredSeconds)` plus jitter after a successful HTTP cycle. The server cannot force a longer wait by advertising a larger interval. APK presence of wake references is verified; runtime timing must be measured on the selected binary.
- Target: normal ~60 seconds with jitter; bounded immediate reconnect/resync, then normal pacing while degraded and idle; roughly five-second fast mode only for known pending work with bounded duration; progress via HTTPS even if WSS fails. Restore Gateway readiness quickly, deliver coalesced hints and size-test fallback. Never simulate `ready` while unable to signal or drop compatible requests solely to impose pacing.
- If current v151 timing is confirmed, meeting strict indefinite-offline pacing requires a separate Android approval or an explicit initial-release compatibility exception. [DPC contract](../android/dpc-v151-compatibility.md) records both the gap and regression requirements.

## Remote Gateway communication

```mermaid
flowchart LR
  D["DPC and browser"] <-->|"Existing HTTPS and WSS origin"| R["Fleet application endpoint"]
  R --> A["Authenticate and authorize scoped operation"]
  R <-->|"Bounded typed transport stream"| G["Remote Gateway"]
  G <-->|"Admit, renew, close, status"| A
  A --> C[("Custom durable state")]
```

Fleet-owned route adapter validates exact public paths, methods, viewer origins and device credentials/tickets. It binds the admitted peer to a private typed transport stream to Gateway; this is a narrow application handler preserving WS frame semantics, with no arbitrary HTTP forwarding, new origin configuration, or reverse proxy infrastructure. Gateway runs peer routing, connection epochs, stream ownership, ordering/limits and live state. Prefer short-lived scoped private claims over forwarding public credentials to Gateway. Enforce authenticated private service identity; admit/refresh/close only requested host/session/action. Refresh grants with fresh RBAC data and revoke on lifecycle/team changes; fence lost peers and reconnect by session UUID/epoch. Media frames are ordered per lane; no implied ordering across lanes or across reconnect. Gateway restart clears in-memory peers; new admission reads authoritative session state, and wakes catch up via durable work. Validate cost of the same-origin bridge for long-lived upgraded connections and Fleet native path latency. If this contract fails on v151, revisit boundary at a gate; a separate publicly reachable Gateway URL cannot by itself satisfy fixed wake paths.

For Custom DPC Wake, a signed `POST /remote/ws/wake/register` returns a same-authority, single-use lease redeemable for 30 seconds in the Authorization header of `GET /remote/ws/wake`. Fleet checks the current key and native host binding before upgrade and while the connection is active. The private Gateway authenticates Fleet separately over TLS and routes by host UUID and generation. It sends `ready` and coalesced `wake` hints; the public frames contain no command data. The WSS session lasts at most three minutes before re-registration.

Fleet writes the command and its Wake intent in the same Custom MySQL transaction. The dispatcher reads only due intents, retries temporarily failed signals, and drops expired hints. Gateway has no database credentials. Signed HTTPS polling and result submission work independently of Gateway and retain their existing command expiry and idempotency rules.

| Transport failure | Expected behavior and validation |
|---|---|
| Wake hint is delayed, duplicated or lost | Keep committed work eligible; coalesce hints and let HTTPS retrieve pending work. Check queue age and receipt deduplication after reconnect. |
| Gateway or private stream restarts mid-session | Fence the old epoch, close affected sockets, reacquire admission and reconcile the latest committed state. Verify wake replay and that late results cannot revive a closed lease. |
| Authorization data unavailable or scope changes | Deny new admission or renewal that requires it; expire or revoke active grants, close both peer ends and record the reason. Measure closure latency under an unavailable control path. |
| File receiver slows or a lane reaches capacity | Limit queue bytes and frame retention, throttle or close the affected transfer, and reconcile its outcome. Verify heartbeat, command and remote input latency while other streams stay active. |

## File transfer architecture

```mermaid
flowchart LR
  UI["File Explorer"] --> P["Fleet file authorization and audit"]
  P --> Q[("Durable request and status")]
  Q --> H["Queued metadata via heartbeat"]
  UI <-->|"Scoped live stream"| G["Gateway file lane"]
  G <-->|"Device and viewer frames"| D["Device storage"]
  G -. "Outcomes and transfer audit" .-> P
  H --> D
```

Use separate wake/control, video and file lanes with independent bounded queues, deadlines and concurrency. Keep only small metadata in durable file requests; stream bulk bytes, don't store them in Redis or SQL. Enforce path/root/type/size/role, scope/expiry, chunk sequencing/hash, complete vs cancelled outcome and bounded resume. Per-peer overload must throttle/shed affected transfers without starving control, heartbeat, or other viewers. Test live listings, cached/queued availability and mixed authorized peers.

## APK distribution

```mermaid
flowchart LR
  Admin["Authorized APK operator"] --> Repo["Validate and record package metadata"]
  Repo --> Files[("Immutable APK bytes")]
  Repo --> Cmd[("Targeted installation command")]
  Cmd --> D["DPC catalog or command fetch"]
  Files --> D
  D --> Outcome["Correlated installation outcome and inventory"]
```

Separate provisioning APK and app catalog bytes. Preserve APK IDs/version fields, SHA-256, file download/integrity, assignment precedence and result mapping. `apk-management` owns desired assignment while observed installed state comes from device inventory. Use scoped download, restart-aware staging, integrity and referenced-byte retention. Production DPC signing happens separately.
