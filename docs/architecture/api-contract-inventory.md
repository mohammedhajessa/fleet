# API and wire contract inventory

**Evidence:** legacy `f71cb963…:server/mdm/android/dpc/{service.go,service/handler.go,android.go,remote/}`; working Kotlin DPC under `android-dpc-app/app/src/main/java/com/fleet/dpc/`; [verified selected v151 APK](../android/dpc-v151-compatibility.md). Raw route registers collected from Git objects; no calls to a live endpoint. Use xref to [official Fleet integration](fleet-integration-points.md) for native endpoints.

## Device and provisioning surface

Paths in the table are relative to `/api/v1/fleet/android_dpc` unless rooted separately. Compatibility includes content types, bounds, casing, error/ack semantics and `v1` routing even when a server declares `/_version_/`.

| Method and path | Caller/authentication | Request/response contract and owner |
|---|---|---|
| `POST /bootstrap` | Enrollment secret or permitted IdP bootstrap context; server-side validation | `enroll_secret`, mode and `assignment_to`; `enrollment_token`, `server_url`, `apk_url`, `management_mode`, expiry, optional provisioning payload. `android`. |
| `POST /enroll` | Enrollment token | `token`, `device_identifier`, `assignment_to`, `management_mode`, DPC version and optional hardware/OS/apps/capabilities; existing response `device_identifier`, `secret`, `server_url`, optional mode. Reservation/retry must preserve identity. |
| `GET /apk` | Public provisioning download with existing setup/publication gating | Exact approved DPC APK bytes, no private keys; the QR carries package/receiver and accepted checksum metadata. |
| `POST /heartbeat` | Body `device_identifier`, `secret` | DPC version, hardware/OS/app inventory, capability report, profile checksum/read-back, optional `inventory_reporting_version`, `inventory_baseline`, `profile_schedule_protocol`, `profile_schedule_nonce`. Response `commands`, `file_requests`, `heartbeat_interval_seconds`, `gateway_url`, `inventory_reporting`, optional schedule plan/block flag. Accept dormant fields without adding Notifications. `android` plus policies/files. |
| `POST /results` | Body device identity/secret | `results` by `command_uuid`, status, `error_code`/`error_message`, policy verification/read-back and kiosk state; `file_results` by request UUID. Preserve partial acceptance and retry idempotency; app journal clears acknowledged results only. |
| `GET /catalog`, `GET /apps/{app_id}/apk` | `X-Fleet-DPC-Device-Identifier` and `Authorization: Bearer` secret (`handler.go:532–537,646–653`) | Catalog `apps[]` contains numeric ID/package/version/real-version/name/file/SHA/size/URL; bytes map immutably to allowed artifact/assignment. `apk-management`. Validate size/range/resume behavior against v151; do not assume broad bearer reuse. |
| `/dpc/config-update` and `fleetdpc://config/update` | Historical web handoff; approved signed configuration and target proof | Public presentation, signed payload envelope and embedded key validation preserve identity when server changes. Sign/send operator calls remain authorized. |

Inventory v1 acknowledges per-section baseline hashes for `hardware_info`, `os_info`, `app_inventory`; missing/`request_full` resets the client baseline without invalidating device identity. Schedule v1 uses nonce/revision, `server_time_ms`, `expires_ms`, ordered `states` and `fallback`; each state carries `at_ms`, `profile_json` and `checksum`. Use fixture equivalents of `apply_profile`, app install/update/remove and permissions, lock/kiosk recovery, configuration signed move, `start_remote_session` (`session_uuid`, `gateway_url`, `token`, quality), and queued file work. Validate known vs unsupported commands via actual dispatcher and preserve result bounds and wire field names; no new OTA update or notifications system.

Source contract specimens to capture before implementation:

- Key existing command names from `CommandExecutor.kt:224–262` are `lock`, `wipe`, `reboot`, `clear_passcode`, `set_passcode`, `change_passcode`, `unlock_device`, `install_app`, `update_app`, `uninstall_app`, `set_app_hidden`, `set_app_permission`, `set_permission_policy`, `set_kiosk_mode` (fenced dispatcher), `apply_profile`, `start_remote_session`, `stop_remote_session` and `config_update`; also characterize helper-dispatched package launch/enabled/suspension and settings actions. Existing dormant notification dispatch is out of scope. Use the actual command dispatcher and operation-specific payload schemas, not command names alone, as goldens.
- With both kinds of work present, `/results` can receive `file_results` and `results` in one request. Preserve successful file answers even when a command result in the same request fails validation where the legacy contract does so. Do not equate any HTTP failure with client identity erase or acknowledge results the server has not committed. Inspect existing acknowledgement-gated destructive behavior only with authorized safe test cases.
- File device connection uses query `device_identifier` with legacy `token` when connecting or reconnecting; text envelopes carry `type` and `request_id`. Example live types: `files.roots`, `files.access`, `files.list`, `files.thumbnail`, `files.mkdir`, `files.move`, `files.copy`, `files.delete`, `files.download.start`, `files.upload.start`, `files.upload.finish`, with correlated results. Frame checksum/offset and cancel need fixtures across buffers/retries (`FileSessionManager.kt:145–150,190–217,732–746`).

## Operator surface

All rows use Fleet user/session plus per-entity action authorization, including bulk and upload/delete. These are grouped exact legacy route families, not new public APIs.

| Prefix relative to DPC base | Methods and suffixes to map |
|---|---|
| `/enrollment_tokens` and `/provision` | GET/POST collection, DELETE `/{id}`, GET `/provision`; existing authorized bootstrap/QR semantics |
| `/commands` and `/devices/{host_id}` | POST `/commands`, GET device, PUT `/assignment` |
| `/config_updates` and `/hosts/{host_id}/config_updates` | GET `/settings`, POST `/sign`, POST `/send`, GET host config update statuses |
| `/apps` | GET/POST collection, GET/DELETE `/{id}`; PUT/GET `/{app_id}/assignments`, DELETE `/{app_id}/assignments/{assignment_id}` |
| `/hosts/{host_id}/apps/{app_id}` | POST `/install`, `/update`, `/uninstall`, `/remove`, `/enable` |
| `/hosts/{host_id}/packages/{package_name}` | POST `/enabled`, `/hidden`, `/suspended`, `/permission`, `/launch` |
| `/hosts/{host_id}` | POST `/lock`, `/unlock`, `/reboot`, `/wipe`, `/set_passcode`, `/change_passcode`, `/clear_passcode`, `/permission_policy`, `/kiosk`, `/all_files_access_settings`; GET `/kiosk/{command_uuid}`. Preserve approved API-only behavior without enabling hidden UI by default. |
| `/hosts/{host_id}/remote_sessions` | GET/POST collection; GET `/{session_uuid}`, POST `/{session_uuid}/refresh`, POST `/{session_uuid}/stop` |
| `/hosts/{host_id}/file_grant`, `/file_request` | POST grant or request; GET `/hosts/{host_id}/file_request/{request_uuid}` for correlated result |
| Legacy `/hosts/{host_id}/notifications…` | Inventory only; not a target route family. Preserve historical records and confirm excluded-surface acceptance with the owner. |

## Gateway surface, exact public paths

| Path | Wire and authentication requirements |
|---|---|
| `POST /remote/ws/wake/register` | Same configured HTTPS origin, empty body, `Authorization: Bearer` device secret and `X-Fleet-DPC-Device-Identifier`. Small v1 response `{version, path, token, expires_in_seconds}`; expected fixed `/remote/ws/wake` and lowercase hex token of length 64. No redirect. |
| `GET /remote/ws/wake` | WSS upgrade on same origin, scoped lease provided as Bearer, version-1 JSON `ready`/`wake`; confirm authorization, expiry, generation and readiness. Ready triggers a fetch; do not use wake as command source. |
| `GET /remote/ws/device`, `/viewer`, `/control` | Separate upgraded paths; preserve existing scoped device/viewer/session credentials placed in legacy URL query where required (`WsClient.kt`) and viewer origin binding. Match binary screen frame and control text/input/quality and close/reconnect behavior. Enforce single authorized session and bounded lanes. |
| `GET /remote/ws/files/device`, `/files/viewer` | Device ID + credential or scoped viewer grant per legacy route; preserve v151 query compatibility and prevent all URL credential logging. File browsing metadata may be queued via heartbeat. Live binary transfer carries a length-prefixed JSON header and payload; preserve size, offset, integrity and text result/correlation (`FileSessionManager.kt`). |

**Internal private operations** (proposed): admit/renew/close scoped stream, deliver best-effort wake hints after commit, report session/transfer outcomes, batch resync epochs or peer revocations. No public admin, generic forwarding, cross-client secret replay or SQL query endpoint. Upstream Fleet host/MDM/profile/label/software APIs remain at their official paths; extending their projections needs explicit regression proof. Fixtures are required for exact session handshake/frame values, command payloads, HTTP status/empty response handling, device version capability and deployment origin/prefix cases where source-to-APK parity is unproven.
