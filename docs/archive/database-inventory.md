# Phase 0 — Database and migration inventory

## Observed ownership

Legacy Compose provisions one MySQL database and application user named `fleet`; patched Fleet and the Gateway share it. The Fleet MySQL migration engine (`fleet prepare db`, separate Goose table/data journals) owns the deployed code's migration path. DPC tables and Fleet's `host_mdm` additions are part of that same history. There is no independent `fleet_custom` migration runner, DB account, schema or second Redis instance in the supplied runtime configuration.

Evidence: legacy `compose.yaml`, `scripts/gateway.go`, `scripts/ops.py`, and committed objects in `fleet/`: `f71cb963…:server/datastore/mysql/{android_dpc.go,dpc_mysql.go,hosts.go,migrations/}`, `server/mdm/android/dpc/datastore.go`, `cmd/fleet/prepare.go` and `server/goose`. The patched DPC datastore wrapper is a package interface over shared MySQL, not a separate ownership boundary.

| Legacy migration ID and suffix | Schema/behavior introduced | Target data responsibility |
|---|---|---|
| `20260916000000_AddAndroidDPC` | `host_mdm.android_provider` and `android_management_mode`; `android_dpc_enrollment_tokens`, `android_dpc_devices`, `android_dpc_commands` | Fleet owns `host_mdm`; custom `android` owns enrollment/device/command records. Identify how provider/mode and host identity are represented via a supported adapter. |
| `20260917000000_AddAndroidDPCApps` | `android_dpc_apps`; version, package, SHA/archive metadata | `apk-management`; bytes are separately persisted and must match metadata. |
| `20260917175616_AddAndroidDPCAppAssignments` | `android_dpc_app_assignments`, references APK rows, migrates existing targeting | `apk-management`; preserve references, assignments and effective precedence. |
| `20260921120000_AddAndroidDPCAppUnavailablePolicy` | Extends assignment policy with `unavailable` | `apk-management`; preserve per-host hidden/removal behavior. |
| `20260922000000_AddAndroidDPCAppPackageUnique` | Consolidates older package rows, remaps assignments and creates unique package index | `apk-management`; retain historical transformation and installed/catalog references. |
| `20260922010000_AddAndroidDPCAppRealVersion` | Adds real manifest package version fields separate from catalog versions | `apk-management`; preserve APK updates, actual version and references. |
| `20260928000000_AddAndroidDPCCapabilities` | Nullable capabilities JSON on `android_dpc_devices` | `android`/`monitoring`; explicit false vs absent is significant. |
| `20260929000000_AddAndroidDPCNotifications` | `android_dpc_notifications` | Legacy excluded feature. Retain recovery/retention evidence; disposition requires owner confirmation. |
| `20261006000000_AddAndroidDPCRemoteSessions` | `android_dpc_remote_sessions`; session states, nullable revocable credential hashes, expiry and unique active-host slot | `remote`; retain state/audit without preserving ephemeral peers as live. |
| `20261013000000_AddAndroidDPCFileAudit` | `android_dpc_file_audit` | `file-management`; preserve actor, device, operation and retention. |
| `20261014000000_AddAndroidDPCFileGrants` | `android_dpc_file_grants` | `file-management`; bind authorization and expiry to the correct host. |
| `20261015000000_AddAndroidDPCFileRequests` | `android_dpc_file_requests`, UUID and expiry, pending/succeeded/failed/expired lifecycle | `file-management`; preserve result and in-flight work semantics. |
| `20261101000000_AddAndroidDPCAssignmentTo` | Nullable, unique `assignment_to` on DPC device; NULL allows old records | `android`; preserve collation, uniqueness and unassigned legacy records. |

## Cross-owner dependencies to preserve

- `NewDPCHost` consumes token/links a device and directly inserts or updates `hosts`, `host_mdm` and `mobile_device_management_solutions` in the same transaction. Commands identify Fleet hosts by UUID; operator UI and many app/remote/file rows use numeric host IDs. Enrollment, restore and system split must preserve the stable mapping and credential/ownership joins.
- Heartbeat and policy results project host inventory, software, mobile status and activities. The datastore writes `host_mdm_actions` for commands and uses Fleet labels and Android profile metadata. Whole-profile schedules and per-device exceptions live in Fleet profile JSON today. Host listing/search and deletion reach neighboring custom tables; preserve cleanup/revocation and the distinction between historical audits and live session/credential state.
- The Gateway reads `hosts`, `host_mdm`, DPC device/command/file/app/session rows and Fleet profile/label/membership tables, and updates session state/metrics and file audit. Redis is not the durable command store. Switch data access only after defining authoritative ownership, host lifecycle events/reads and recovery behavior.
- `android_dpc_apps` metadata references APK bytes in the apps volume (DPC provisioning APK is independently mounted). File Explorer live bytes generally reside on devices; pending file metadata/audit is in MySQL and browser caches/state are separate. Check configured external object stores and additional upload paths before finalizing a recovery set.

## Journal evidence and order

| Source or record | Inventory |
|---|---|
| Legacy `patches/series.json` | 638 expected migration IDs (629 table, 9 data) on original custom stack. |
| Legacy effective v4.94.1 build | 688 IDs (679 table, 9 data). All 688 migration source SHA-256 values were independently recomputed from the retained Git blobs and exactly matched the saved build record; all 638 historic hashes were unchanged. Fingerprint `f908dac32004ae19759a952fb752143e3573b33667bf5845f85ec60f194b9642`. All 50 additions are below the historical applied table watermark. |
| Official v4.96.0 source | GitHub tree listings at the verified commit contain 694 numbered table and 9 data migration source files (excluding tests). This is a source inventory, not an applied journal. |
| Reported legacy v4.96.0 port | 716 IDs; reported v4.94.1→v4.96.0 difference 28, including 20 below watermark (direct 638→716 adds 78, including 70 below watermark). The current candidate tree/journal was not independently reconstructed. |
| Supplied local SQL dump | One `fleetcustom-validation-8271c56d4d` lab dump and metadata (`.state/backups/`). SHA-256 matched; static scan found 249 base-table declarations, including all 10 `android_dpc_*` tables; the metadata records MySQL 8.4.13, 688 IDs and `verified_restore: true`. No restore was rerun and no row data is quoted. |
| Production | UNKNOWN. Legacy `README.md` reports one prior inspection of MySQL 8.0.44, 244 tables, 637 applied IDs; production docs describe a later diagnostic restore/migration to 638. Historical examples/lab receipts are not the current journal, source schema or grants. |

Fleet's normal Goose ordering skips unapplied IDs below a watermark. The prior compatibility port adds an exact starting-inventory backfill policy and durable attempt journal for isolated rehearsal; working deploy guards still reject these live gaps. MySQL DDL may commit partially, so neither retry nor image rollback is automatically safe. Retain exact applied Go/SQL artifacts on the recovery side. For the new v4.96.0 design, first reconcile the actual production journal and encrypted/persistent state, then define Fleet-owned and custom-owned import/migration with matching host references, no cross-schema foreign keys, least privileges, deduplication and rollback/restore criteria. Require pre/post schema and journal verification, representative populated previous schema, idempotency, orphan detection, interrupted/partly applied changes, and separate restore tests. No database or migration was executed in Phase 0.
