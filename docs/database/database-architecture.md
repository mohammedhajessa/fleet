# Database ownership and consistency

**Proposed** (ADR-006/010). One official MySQL server; independent schema owners, pools, grants and migration journals. No cross-database FKs, joins in domain repositories, or transactions spanning the schemas. The two schemas sharing a server does not make cross-owner SQL an integration API.

| Existing data (legacy) | Target owner and treatment |
|---|---|
| `hosts`, `host_mdm`, `mobile_device_management_solutions`, Fleet users/sessions, teams/labels/membership, native `android_devices`, official profile/vitals/activity/software state and `host_mdm_actions` | `fleet_core` — preserve native IDs and journals; changes via Fleet-owned services and narrow internal adapters. Do not enroll DPC through a fake AMAPI device record. |
| Custom `host_mdm.android_provider` and `host_mdm.android_management_mode` | Historical custom columns. Import provider/mode into custom identity/management metadata; preserve official MDM state and synthesize the compatible API projection via adapter. Do not add these columns to the official schema. Classify non-DPC values against native provider identity before import. |
| `android_dpc_enrollment_tokens`, `android_dpc_devices`, `android_dpc_commands` | `fleet_custom` — `android` owns token hashes/counters/reservations, device credential digest and identity, assignment, management mode, inventory, and command ledger. Preserve pending IDs and terminal outcomes; new expiry/state policies must not silently discard existing work. |
| `android_dpc_apps`, `android_dpc_app_assignments` | `fleet_custom` — `apk-management`; preserve app IDs, package/version metadata, hashes and host/team/global targeting. Store APK bytes in durable artifact storage; validate on import. |
| `android_dpc_remote_sessions` | `fleet_custom` — `remote`; retain session history/ID/status and approved audit. Fence transient leases/peers on cutover; issue fresh credentials when validated reconnect permits. |
| `android_dpc_file_requests`, `android_dpc_file_grants`, `android_dpc_file_audit` | `fleet_custom` — `file-management`; preserve queued IDs, status, audit, and explicit expiry semantics. Live stream state is ephemeral; device files remain on device. |
| `android_dpc_notifications` | Historical excluded data. Retain protected archive and journal references; no new notification table, job or API. No destruction without owner approval. |
| DPC profile JSON/schedules and exceptions currently in Fleet profiles, custom command status in `host_mdm_actions`, DPC activity/software inscribed into Fleet tables | Extract DPC policy definitions, versions, schedule, targeting snapshots, results and audit to `fleet_custom`. Preserve historical official records; adapter may update Fleet-owned *observed* software/MDM projection using approved Fleet operations. Do not turn desired APK catalog or scheduled custom policies into official owned state. |
| New coordination records | `fleet_custom` needs an enrollment operation key, convergence state and tombstones, transactional pending-work/dispatch state, and an outbox where commit-to-delivery reliability is required. Names/DDL deferred. Use unique keys on logical operation and stable reference, not a second orchestration platform. |

The 13 legacy migration IDs and source checksums are indexed in [Phase 0 database evidence](../archive/database-inventory.md). Treat source schema defaults, collation, `NULL`/missing and credential hash semantics as import contracts, especially `assignment_to`.

**Grants.** Fleet runtime may access only `fleet_core`; custom runtime only `fleet_custom`; separate migration users get schema changes only in their owner schema. Bootstrap/backup/restore identities are operator-scoped; Gateway uses a private authenticated service contract rather than a DB user. Use scoped artifact paths (write for the store owner, read for serving where needed). Run integration tests proving negative grants even though both pools live in Fleet's process.

## Database ownership

```mermaid
flowchart LR
  F["Fleet services and Fleet-owned adapter"] --> FC[("fleet_core")]
  X["Custom repositories and outbox"] --> CC[("fleet_custom")]
  FC --- M["Same MySQL instance"]
  CC --- M
  MF["Official Fleet runner"] --> FC
  MC["Custom migrator"] --> CC
  X -. "Fleet ID and UUID references" .-> F
  G["Gateway"] -->|Private authenticated contract| A["Fleet application transport adapter"]
  A --> X
```

## Host identity mapping

```mermaid
flowchart LR
  I["Device credential and identifier"] --> D["Active DPC device mapping"]
  E["Existing assignment_to value"] --> D
  D --> H["Host reference: numeric ID and UUID"]
  H --> F["Authoritative Fleet host and team"]
  D --> R["Revocation generation and operation record"]
```

Use the immutable identity pair returned by Fleet. Never join by Employee ID, IP, hardware name or unverified caller UUID. For new enrollment, reserve a unique custom operation and proposed Fleet UUID before crossing the boundary. The Fleet-owned adapter serializes lookup/create on that operation or generated UUID through a reviewed lock with transaction-safe scope and primary reads; it returns the same committed host across retries (reject ambiguity; do not assume UUID uniqueness in existing Fleet indexes). Custom finalization rechecks the reservation and returned numeric ID/UUID and commits activation and credential binding. Preserve native provider state and protect credentials/operation metadata. This is a proposed implementation proof obligation, not a shipped Fleet API.

| Failure window | Recovery and safety |
|---|---|
| Reservation succeeds; Fleet operation fails or times out | Remain inactive; bounded retry with the **same operation key/UUID**, query primary for committed outcome. Never issue two host IDs for a single operation. Unknown outcomes stay pending; no deletion by guess. |
| Fleet commits; activation fails or client misses reply | Reconcile the reserved host using the same pair; atomically consume token/use, activate mapping and retain response replay semantics. If replaying credential material is required, use bounded encrypted retention with explicit lifecycle; prove it from client fixtures. Do not issue a replacement secret merely on transient retries. Abandoned provisional hosts require reviewed cleanup. |
| Host deleted, team moved or credentials rotated while custom work exists | Fleet lifecycle adapter triggers invalidation; DB primary existence/team and custom generation checks gate grants, delivery and results. Close active leases via bounded revocation and periodic rechecks; batch reconcile missed single/bulk/automated hooks. Supersede/cancel pending work as appropriate, tombstone mapping, never resurrect from stale retry. In-flight commands already handed to a device may complete; record and reconcile the outcome. |
| Durable command is saved but Fleet action/status projection or wake fails | Dispatch from committed custom queue only. Replay typed outbox with stable event IDs; if Fleet activity has no dedupe seam, keep authoritative audit in custom and omit unsafe duplicate projection until a seam is approved. Do not block device receipts on view projection. |
| Artifact write/DB metadata commit boundary | Stage, stream/hash and authorize before publishing immutable bytes, then commit metadata reference. Partial writes invisible; reconcile missing/orphaned bytes only after a retention window and proof of no references. Back up files together with both DBs. |

Batch host reads and targeting lookups; avoid per-device Fleet DB scans for wake or UI lists. Define version/generation checks on profile updates, expiries and revocation. Test races, ambiguous commit, retry, deletion, orphan detection, data reimport and separate privileges before promoting.

## Consistency conditions for acceptance

- **Duplicate enrollment.** Derive a stable operation key from verified existing enrollment context. Confirm that v151 supplies enough information before enabling retries. Persist the request fingerprint, reserved use, proposed UUID, returned ID, generation, state, attempt count and next retry in `fleet_custom`. Do not log secrets. Concurrent matching requests converge on one result and consume one token use. Reject conflicting reuse. If a retry cannot be distinguished safely, hold for review.
- **Transaction failure.** Roll back only the failing local transaction. After a lost commit response, read authoritative state before retrying. Reconcile incomplete operations periodically and after restart with bounded backoff. Quarantine ambiguous matches and alert on age or retry exhaustion. Prove convergence by interrupting each write boundary and replaying duplicates.
- **Deletion and orphaning.** Reconcile mappings against primary Fleet ID/UUID pairs in batches. A lookup outage suspends authorization without proving deletion. Confirmed deletion fences credentials, revokes grants and leases, and tombstones the mapping. Quarantine orphaned dependent rows with audit history. Never auto-bind a reused ID or purge records during reconciliation. Require approved retention and reference checks before cleanup.
- **Historical order and recovery.** Follow the [transition plan](migration-strategy.md). Compare applied IDs and hashes separately for Fleet tables, data and custom migrations. Resolve below-watermark gaps and dependencies before selecting a path. Quiesce writes and capture both journals, databases, artifact digests, configuration and release IDs at a common checkpoint. Prove ID mappings, token counts, revocations and queued outcomes after restore. Fence stale sessions and reconcile post-checkpoint revocations before traffic resumes. Allow image-only rollback solely within proven schema compatibility. Otherwise use a matched restore under approved recovery limits.
