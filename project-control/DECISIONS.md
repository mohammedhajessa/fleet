# Project Decisions

The decisions table records owner-approved decisions. The open architecture decisions index tracks proposals separately until the owner approves them.

| ID | Decision | Status |
|---|---|---|
| D-001 | Use official Fleet repository as a pinned Git submodule. Do not edit upstream files directly. | Approved |
| D-002 | Isolate custom business logic into modules, adapters, and contracts; keep Fleet integration minimal. | Approved direction; exact process boundary requires ADR |
| D-003 | Separate Fleet-owned schema from custom-platform schema and migration ownership. | Approved |
| D-004 | Use Docker Compose on one target VM for the current deployment scope. | Approved |
| D-005 | Use official prebuilt MySQL and Redis images, pinned to reviewed versions/digests. | Approved direction |
| D-006 | Build a custom Fleet image from pinned official source plus reviewed integration changes. | Approved direction |
| D-007 | Remote Gateway is a separately deployable service. | Approved |
| D-008 | Worker should reuse backend image with a different command when technically supported; no separate image by default. | Approved direction |
| D-009 | Do not create a separate Fleet Sandbox deployment. | Approved |
| D-010 | Reverse proxy, Nginx, DNS, firewall, NAT, and external network administration are outside project scope. | Approved |
| D-011 | Do not implement custom Notifications. | Approved |
| D-012 | GitLab CI/CD, Runners, Pipelines, and Registry automation are out of scope for now. | Approved |
| D-013 | Fleet update discovery is run manually by the operator. | Approved |
| D-014 | Preparing a new release requires explicit first approval. | Approved |
| D-015 | Deploying a prepared release to the production VM requires separate explicit approval. | Approved |
| D-016 | Do not deploy automatically after build or tests. | Approved |
| D-017 | Preserve current required functionality, device identity, enrollment, and DPC upgrade compatibility. | Approved |
| D-018 | Enrollment requests Employee ID only; no employee name; English prompt. | Existing requirement to preserve |
| D-019 | Heartbeat targets: 60s normal, 5s fast mode only when work is pending, inventory every 15m, with jitter. | Target; validate against current implementation |
| D-020 | Durable commands must be persisted before wake signaling; wake/WebSocket failure must not lose commands. | Approved requirement |
| D-021 | Custom licensing/entitlement must not impersonate Fleet Premium. Any entitlement-changing patch requires separate authorization review. | Mandatory constraint |
| D-022 | No feature is removed until an equivalent replacement passes regression tests. | Approved |
| D-023 | Local/manual tests and temporary test dependencies are allowed; no separate full Fleet Sandbox deployment. | Approved clarification |
| D-024 | The first Fleet Platform release must use official Fleet v4.96.0 (`fleet-v4.96.0`, commit `74050d0ebf40a13febb3b1a1d9273072a9a9a9a0`, tree `0eaee3e0aad2b1bb0749015d01bb8c738f58275b`). Use legacy versions and ports as preservation evidence. Evaluate upstream equivalents and minimum integrations without adopting the legacy stack. Pin `upstream/fleet` only after inventory and architecture review, under approved implementation scope. Future Fleet upgrades use the manual workflow. | Owner approved 2026-12-12; official provenance verified in Phase 0; Gitlink change deferred |
| D-025 | Gate 0 accepted. Phase 1 authorized for architecture documentation and ADRs only; Phase 2 requires separate approval. Preserve existing source, Gitlink and historical evidence. | Owner approved in Phase 1 directive |
| D-026 | Reuse existing Android DPC v151 for the initial platform. Backend adapts to the APK; no APK or Android changes, signing or production key generation in this scope. Experimental signers are accepted for development/testing; owner establishes production signing separately, with approved cohort and Device Owner transition. | Owner approved requirement; exact test artifact documented, production signer deferred |
| D-027 | Exclude OpenBao/external secrets-management integrations, automated deployment and custom Notifications. Preserve historical notification records and dormant client code pending a separate approved decision. | Owner confirmed in Phase 1 directive |

## Gate 1 owner direction — 2026-12-12

| ID | Owner direction | Authority |
|---|---|---|
| D-028 | Prefer isolated in-process modules, minimal Fleet hooks and integrated Dashboard. Keep Gateway independent. Require verified technical need for a separate API. Use official prebuilt MySQL and Redis and build only required applications. | Confirmed direction. Detailed ADRs remain proposed. |
| D-029 | Experimental signing is acceptable for development and tests without permanent certificate retention. Preserve v151 application identity and contracts. Document production signing and any client changes separately. | Confirmed constraint. No signing action. |
| D-030 | Treat 100–120 requests/s for 600 devices as a source estimate. Require widespread outage validation and explicit database failure and recovery handling. | Confirmed review requirement. No runtime measurements. |
| D-031 | Prepare the [Gate 1 review](../docs/architecture/architecture-decision-summary.md) and [Phase 2 plan](../docs/archive/reviews.md#classification-mandate) only. | Historical Gate 1 scope. D-032 supersedes the Phase 2 authorization hold. |

## Deferred Git activation

**D-032 — Owner approved, 2026-12-12.** Continue Phase 2 analysis and classification in the planning pack. This direction supersedes earlier Phase 2 holds and any immediate Git activation instruction. Individual ADR decisions remain separately recorded. Preserve all existing repository structures, history, configuration and working state. Only read-only historical Git inspection is permitted.

```yaml
git_workflow:
  status: approved_deferred
  activation_phase: 3
  target_repository: fleet-platform
  apply_to_legacy_repository: false
  apply_to_current_planning_workspace: false
  remote_push_authorized: false
  ci_cd_enabled: false
```

Stop at Gate 2 for approval of the patch dispositions and feature migration map. Require separate explicit Phase 3 authorization before creating `fleet-platform/`. Its [first work package](../docs/archive/reviews.md#foundation-mandate) activates the [Git workflow](../docs/development/git-workflow.md) exclusively in that independent repository. No historical Git metadata transfer, retroactive milestone tags, external project remotes or pushes are authorized.

## Phase 2 execution

**D-033 — Owner authorized, 2026-12-12.** Execute the full [classification plan](../docs/archive/reviews.md#classification-mandate), maintain control records and submit Gate 2 recommendations. D-032 remains in force. Use the existing architecture as the mapping baseline. This authorization does not separately ratify each proposed ADR or authorize implementation, replay, retirement or production work.

## Open Architecture Decisions

| ID | Recommendation | Record and evidence | Status |
|---|---|---|---|
| ADR-001 | In-process modules plus separate Gateway | [Backend process](../docs/adr/ADR-001.md) | PROPOSED |
| ADR-002 | Four initial services, bounded transport | [Docker runtime](../docs/adr/ADR-002.md) | PROPOSED |
| ADR-003 | Embed custom lazy routes and UI entry points | [Dashboard](../docs/adr/ADR-003.md) | PROPOSED |
| ADR-004 | Verify immutable images and transfer by approved archive | [Image transfer](../docs/adr/ADR-004.md) | PROPOSED |
| ADR-005 | Coordinate backups and require proven matched recovery | [Recovery](../docs/adr/ADR-005.md) | PROPOSED |
| ADR-006 | Separate database owners and reconcile idempotent operations | [DB consistency](../docs/adr/ADR-006.md) | PROPOSED |
| ADR-007 | Preserve native AMAPI and custom client under separate provider contracts | [Coexistence](../docs/adr/ADR-007.md) | PROPOSED |
| ADR-008 | Select hash-verified v151 bytes, separate production signing and scope client changes | [DPC and signing](../docs/adr/ADR-008.md) | PROPOSED |
| ADR-009 | Durable commands and best-effort wake; measure v151 timing gap | [Communication](../docs/adr/ADR-009.md) | PROPOSED |
| ADR-010 | Match actual journal and recovery set before selecting import/upgrade | [Migration](../docs/adr/ADR-010.md) | PROPOSED |
| ADR-011 | Extract features selectively and prove equivalence before retiring patches | [Fleet integration](../docs/adr/ADR-011.md) | PROPOSED |

## Gate 2 submission

**D-034 — Proposed, 2026-12-12.** Submit [124 dispositions](../docs/patches/patch-ledger.md) and the [feature migration map](../docs/patches/feature-map.md) subject to the [Gate 2 holds](../docs/archive/reviews.md#gate-2-submission). Preserve native entitlement checks and retain legacy evidence. No approval inferred. D-032 still requires separate Phase 3 authorization before repository creation.

## Gate 2 approval and Phase 3 authorization

**D-035 — Owner approved, 2026-12-12.** Gate 2 and D-034 accepted with all holds. Activate D-032 exclusively in the independent fleet-platform repository. Use main, develop and temporary feature/* only. Phase 3 uses feature/platform-foundation. No project remotes or pushes. Tag only approved implementation milestones. Pin official Fleet v4.96.0 immutably. Keep four services and independent schemas. Phase 3 covers foundation contracts, composition and tests. Stop at Gate 3.

**D-036 — Owner approved, 2026-12-12.** Import current Android source independently, increment versionCode, build, experimentally sign, test and retain a fresh APK with provenance. Preserve com.fleet.dpc and wire contracts. v151 is now reference only. This supersedes older binary-only requirements including the release-artifact portion of ADR-008. No production signing, deployment or device upgrade is authorized.

## Phase 3 implementation record

**D-037 — Engineering decision pending Gate 3 review.** Materialize verified Git objects using a separate temporary index and checkout. Stage the dedicated Go module under server/fleetcustom, since Fleet owns server/platform. No legacy patch is an approved composition input. Keep all production integration calls deferred to a separately authorized extraction slice.

**D-038 — Engineering decision pending Gate 3 review.** Use 152 as the next source versionCode and retain versionName 1.0.0. Build with system trust defaults and a fresh isolated experimental signing key. Keep the APK and a manifest locally, with a second sanitized manifest in Git. No upgrade or production eligibility inferred.

## Foundation validation and documentation

**D-039 — Owner direction, 2026-12-12.** Gate 3 remains pending. Preserve the accepted foundation and Android 152. Complete full build and isolated lifecycle, database and security validation. No extraction, production work or signing changes. B-007 blocks only affected use.

**D-040 — Owner direction, 2026-12-12.** Keep the implementation plan and four control files authoritative. Consolidate past reviews, organize durable evidence by responsibility and present future gate summaries in the response. No new phase directories or routine task reports.

## Gate 3 approval and continuity authorization

**D-041 — Owner approved, 2026-12-12.** Approve Gate 3 at the reviewed Phase 3 baseline `45c83ea`, subject to every outstanding validation requirement. Complete the approved local merges and annotated `gate-3-approved` milestone. All existing blockers retain their dispositions.

**D-042 — Owner authorized, 2026-12-12.** Implement and test the baseline cross-agent continuity protocol. Reuse Git and existing records. Keep the current checkout and execution environment. Use disposable fixtures, and report which Codex and OpenCode checks actually ran. Phase 4 requires owner acceptance of the continuity workflow and explicit authorization.

**D-043 — Engineering decision pending continuity acceptance, 2026-12-12.** Use the existing Git checkout and project-control records for handoff. Coordinate the sanctioned writer on WSL with `flock` and run isolated long jobs under `tmux`. Use the existing Windows OpenCode executable with an explicit WSL command path for the disposable pilot. Defer native OpenCode installation, session hooks and backup infrastructure pending a demonstrated need and owner approval as applicable.

**D-044 — Owner direction, 2026-12-12.** Require the authenticated B-013 pilot first. On success integrate D-043 through develop and execute Phase 4 in plan order through Gate 4 review. Pilot passed (WORK_LOG). Retain all other validation, licensing and scope conditions. No Android changes, production access, signing, migration, deployment or patch retirement.

**D-045 — Owner approved, 2026-12-12.** Implement B-014 secure recovery under P4-03. Preserve v152, existing workflow and unique Assignment-To. Never return existing secrets on identifier or assignment matches. Quarantine ambiguous enrollment and require controlled recovery. Close only on verification; all other holds remain.

**D-046 — Owner approved, 2026-12-12.** Use Ubuntu WSL for isolated runtime validation with the four-service architecture. Bring forward only integration-test Compose work; keep history and production separate. Native licensing and B-007 remain in force. One physical Android device is available for later supervised acceptance.

**D-047 — Owner direction, 2026-12-14.** Use the dedicated OnePlus OPD2415 (Android 16, ADB `65ef32ec`, Host #4, v152 Device Owner) for applicable physical development and acceptance. Mobile MCP, ADB and scrcpy are development-only; routine testing needs no repeated approval. Factory reset, bootloader/OS changes, unauthorized APK replacement and credential-bearing tunnel tests remain separately gated. Physical-device testing and historical-parity verification are permanent requirements for subsequent applicable work packages. Keep live Google provisioning as a separately tracked acceptance item.

**D-048 — Engineering disposition, 2026-12-14.** Close P4-03 enrollment acceptance under D-044/D-045 on the retained TE/TU/TV, signed SAML, Edge, transfer-reconciliation and untouched Host #4 evidence. Do not repeat completed tests or re-enroll Host #4. External Google provisioning and unverified ngrok cloud capture/log exports move to a separate tracking item. P4-04 H/M/W begins under the approved architecture; heartbeat, inventory, monitoring and wake gaps are P4-04 scope, not P4-03 defects.

**D-049 — Owner direction, 2026-12-14.** Use Fleet's native design system for Android Agent and subsequent custom Dashboard features. Use native Vitals as the Android Agent layout reference. Preserve fields and behavior; verify responsive light/dark presentation on the running Dashboard against OPD2415's existing host. This refinement does not authorize changes to heartbeat, inventory, authentication, monitoring logic or the credential incident hold.

**D-050 — Owner direction, 2026-12-14.** Treat communication, recovery, resource isolation and performance as integrated work within the current approved sequence. Necessary Android changes and a controlled, signer-compatible in-place upgrade of OPD2415 are permitted. Retain the package, Device Owner, host identity, Assignment-To and enrollment, and preserve compatibility during rollout. Do not reset or re-enroll. This does not resolve the exposed-credential hold or authorize replacing credentials using identity alone.

**D-051 — Owner execution directive, 2026-12-15.** Execute Unified Communication & Secure Device Identity in P4-04 without creating a phase or planning document. Require independent device/key binding, supervised recovery for Host #4, normal TLS validation and actual physical/isolated-stack evidence. An unlocked or otherwise unverifiable boot state may use limited trust only with explicit owner approval and supervised device/key verification. Keep the existing downstream feature gates and manual release governance.

**D-051 implementation parameters for review.** Reuse the `httpsig-go` v1.2.0 dependency already pinned by Fleet v4.96.0, with a restricted RFC 9421 P-256 / RFC 9530 profile for Custom DPC and no Fleet native identity reuse. Start with authoritative Custom MySQL key and replay state, 90-second maximum signature lifetime and 30-second future-skew tolerance. This is a lab candidate and does not settle the trust exception or numeric performance limits.

**D-052 — Owner direction, 2026-12-16.** Approve supervised limited trust for the dedicated OPD2415 device (`65ef32ec`, Host #4) in development/testing despite the unlocked bootloader and Orange Verified Boot state. Independently verify the actual device and replacement key; the exception does not apply to production. Preserve the existing enrollment, owner, identity and assignment through a signer-compatible in-place upgrade and secure recovery. Keep public ingress down pending credential recovery and capture verification. Exercise rotation and revocation without requiring a Fleet restart. Characterize progressive 50/200/600-device workloads with 600 as the primary acceptance target; defer 1,000/5,000. Numeric workload limits remain for agreement. No production deployment.

**D-053 — Owner direction, 2026-12-16.** Approve rebuilding the Android builder from the existing pinned recipe if the original image cannot be recovered; present the SDK license for explicit acceptance before using the recipe. Recover the existing compatible experimental signer; do not generate a replacement or uninstall the DPC. Approve progressive 50/200/600-device testing with 600 as the acceptance target and defer 1,000/5,000. Approved limits: issue-to-delivery p95 ≤5 s with Wake and ≤75 s via HTTPS polling, heartbeat p99 ≤1 s, CPU ≤70%, RAM ≤75%, zero lost commands. Continue within P4-04 under D-052's device and ingress restrictions.

**D-054 — Owner direction, 2026-12-16.** Accept the [pinned Android SDK license](../tooling/android-builder/android-sdk-license.txt) and authorize `ACCEPT_ANDROID_SDK_LICENSES=yes` for the existing recipe. Recover the v152 experimental signer from authorized local or previous-workstation materials. If recovered, verify the certificate and prepare signed v153. The owner performs every operation on OPD2415, one confirmed step at a time; the agent prepares the artifacts and verifies backend evidence. Do not generate a substitute key, uninstall or reset the DPC, or reopen public ingress.

**D-055 — Owner direction, 2026-12-16.** The original v152 experimental key is unavailable. Create a dedicated local APK signer for v153 and future builds signed by the new key. Store the keystore under Git-ignored `secrets/android-signing/` and keep its passphrase in secure local storage. This authorizes a new signing identity. It does not authorize uninstalling v152, resetting OPD2415, deleting Host #4, or replacing its enrollment.

**D-056 — Owner direction, 2026-12-17.** The owner reports that OPD2415 has been factory-reset. Prepare and verify a local-signer v153 APK and the P4-04 lab backend for a new independently approved test enrollment. The owner performs all mobile operations one step at a time. Preserve retained Host #4 and do not use its compromised credential or reopen public ingress.

**D-057 — Owner approved, 2026-12-21.** Approved the communication and identity separation architecture on `feature/dpc-identity-separation`. Keep legacy `/bootstrap` and `/enroll` behind a flag (disabled by default whenever Trusted Enrollment is active unless explicitly opted in). Sequence in two phases: Phase 1 unifies Android client subsystems onto Keystore RFC 9421 (`GET` and `POST`) and stable rotation-safe enrollment identity while removing dead legacy Bearer Wake retries and preparing a one-command TLS-enabled Docker Compose test lab script (`scripts/docker-test-lab.sh`); Phase 2 splits `/heartbeat`, `/inventory`, and `/commands`.

**D-058 — Owner approved, 2026-12-21.** Approved the D-057 Phase 2 + v155 implementation plan on `feature/dpc-identity-separation`: (1) upgrade standard HTTPS `POST /api/v1/fleet/android_dpc/enroll` and Android `EnrollmentWorker` (`versionCode = 155`) to generate an Android Keystore ECDSA P-256 keypair and bind `device_signing_keys` v1 (`secret_digest = NULL`, zero static `secret` returned or sent in heartbeats), with server toggle `FLEET_DPC_REQUIRE_KEYSTORE_ENROLLMENT` (default `false` in backend for v151–v154 compatibility, enabled by default in `scripts/docker-test-lab.sh` when TLS is on with `--allow-legacy-enrollment` opt-out); (2) split `POST /heartbeat` (lightweight liveness), `POST /inventory` (delta sync), and `GET /commands/pending` (canonical RFC 9421 `GET`) while moving native `ProjectInventory` outside the `fleet_custom` `FOR UPDATE` row lock; (3) emit cryptographically-gated `401` JSON codes (`clock_skew`, `host_revoked`, `invalid_signature`) and retain manual `Reset enrollment` safety on `host_revoked` (no silent auto-wipe); (4) fix `tests/integration/candidate.py` read-only `node_modules/.cache` mount and add `docker-test-lab.sh inspect-devices`.

**D-059 — Owner direction, 2026-12-22.** Following PR #2 merge (`9679f6e`) and live Host #5 Keystore v155 verification, authorized starting P4-05 Slice 1 (Feature A — Android DPC APK catalog, global/team/host assignment precedence, per-host install/update/uninstall actions, and native-style Dashboard UI) on `feature/p4-05-apk-management`. Keep `fleet_core` and `upstream/fleet` untouched; store APK metadata and assignments in `fleet_custom` (`013_dpc_apps.sql`, `014_dpc_app_assignments.sql`) with soft-deletes preserving least-privilege `SELECT, INSERT, UPDATE` runtime grants; store immutable content-addressed APK bytes outside Git under `FLEET_DPC_APPS_DIR`.

**D-060 — Owner approved, 2026-12-22.** Following PR #3 merge (`9b035ff`, including large ~200 MB APK upload verification on Host #5), authorized P4-05 Slice 2A (per-device Android DPC app controls, runtime permission management, and device power/security actions) on `feature/p4-05-device-controls`. Reuse existing v155 DPC commands (`set_app_hidden`, `set_app_suspended`, `set_app_enabled`, `launch_app`, `set_app_permission`, `set_permission_policy`, `lock`, `reboot`, `wipe`), existing `device_reports.app_inventory` and `device_commands` tables (zero schema changes and zero Android APK rebuild required), enforce protected-package guard (`com.fleet.dpc`) and explicit wipe confirmation (`confirm_wipe: true`), return HTTP `403` for operator denials, and render native Fleet Dashboard UI cards on Host Details (`DpcHostControls` + `DpcDeviceApps`).

**D-061 — Owner approved, 2026-12-22.** Following PR #4 merge (`1cf5593`), authorized P4-05 Slice 2B (Android DPC Configuration Profiles) on `feature/p4-05-policies` with **Kiosk mode explicitly excluded** (`fleetDpcKiosk` omitted from schema, UI, and templates). Store profiles, include/exclude targets, and per-host OS read-back verification states exclusively in `fleet_custom` (`016_dpc_profiles.sql`, `017_dpc_profile_targets.sql`, `018_dpc_host_profile_states.sql`) with soft-deletes preserving least-privilege runtime grants; isolate business logic in `custom/backend/modules/policies/`; reuse existing v155 `apply_profile` + `applied_profile_checksum` / `read_back_profile_checksum` + `policy_verification` contracts (zero Android APK rebuild); mount native Fleet Dashboard UI under **Controls → OS settings → Android DPC profiles** and **Host Details → Details**.

**D-062 — Owner approved, 2026-12-23.** Following D-053 progressive 50/200/600-device scale pass and PR #6 merge (`648239f`), authorized P4-06 Slice 1 (Remote Control `R`) on `feature/p4-06-remote-control` with **Option A (dedicated Remote tab on Host Details)**. Keep `fleet_core` and `upstream/fleet` untouched and preserve zero-APK-rebuild compatibility with Android DPC v155/v156 (`start_remote_session`/`stop_remote_session`, 16-byte binary `SessionProtocol` frames, normalized pointer/text/key/nav input). Persist durable session state and append-only audit in `fleet_custom` (`019_dpc_remote_sessions.sql`, `020_dpc_remote_session_audit.sql`); isolate backend logic in `custom/backend/modules/remote/`; keep `remote-gateway` free of DB credentials with bounded latest-frame-wins video relay and separate control lane over private internal TLS; mount same-origin `/remote/ws/{device,viewer,control}` with host-write authorization, origin binding, hashed scoped tokens, and strict query-token log redaction.

**D-063 — Owner approved, 2026-12-25.** Following PR #7 merge (`2db5341`) and live Host #6 + DPC v157 verification, authorized P4-06 Slice 2 (Remote File Management `F`) on `feature/p4-06-file-management`. Replace legacy always-on static-secret file sockets with on-demand scoped file sessions (`start_file_session`/`stop_file_session` durable commands via Wake + SHA-256-hashed short-lived device/client tokens in `fleet_custom` `021_dpc_file_sessions.sql` and append-only `022_dpc_file_audit.sql`). Isolate bulk file transfers in a dedicated lossless backpressure-bounded Gateway relay hub (`/file-relay/*`, `maxFileRelayRooms = 8`) separate from Wake and Remote Control so file transfers never starve heartbeats or remote screen streaming; isolate backend logic in `custom/backend/modules/filemanagement/`; bump Android DPC to `versionCode = 158` (`com.fleet.dpc 1.0.0`) with `FileSessionManager.startScoped`; mount a dedicated **Files** tab on Host Details using 100% native Fleet SCSS tokens.

**D-064 — Gate 4 Closure & External IAM Certificate Handoff, 2026-12-26.** P4-07 combined regression passed (`upstream/fleet` untouched at `74050d0ebf40a13febb3b1a1d9273072a9a9a9a0`, 9/9 `custom/backend` + `remote-gateway` `-race` tests, 10/10 Python contract/pin/quarantine tests, disposable MySQL 8.4.13 `001`–`022` recovery witness `777fae2cc1a9084c3d68399295361261f5f977b8816026d6cb2148656fbee0f0`, 775/775 Android DPC unit tests, 600-device D-053 scale run, and live physical OPD2415 verification through DPC v161). Per owner clarification for production deployment: the company IAM team issues production TLS certificates externally via OpenBao; Fleet Platform must retain **zero OpenBao/secrets-manager integration** (per AGENTS.md Section 3) and instead consume externally supplied PEM certificate/key files via read-only host mounts outside Git, with **end-to-end TLS enabled on Fleet (`r.TLS != nil`) and Remote Gateway** so it works cleanly behind an enterprise reverse proxy or directly without code or image changes between test and production.

**D-065 — Gate 5 Closure & Phase 6 Authorization, 2026-12-26.** Owner approved closing Gate 5, merging PR #11 (`feature/p5-docker-runtime`), and starting **Phase 6 (Manual Update Engine, Backup/Restore & Rollback)** after complete verification: hardened 4-service `deployment/compose.yaml` (`fleet`, `FROM scratch` `remote-gateway`, pinned `mysql:8.4.13.1`, pinned `redis:7.4.12-alpine`), end-to-end TLS + IAM PEM preflight (`deployment/scripts/preflight.sh`), idempotent `fleet_core` (247 tables) + `fleet_custom` (version 22) migrator (`deployment/scripts/prepare-db.sh`), live VM smoke pass (`fleet-p5-smoke` 4/4 Healthy + restart persistence), and full pre-merge regression pass (`scripts/check-boundaries.py`, 10/10 Python contract/pin tests, Go `-race` across 9 `custom/backend` packages + `remote-gateway`, disposable MySQL 8.4.13 recovery witness `a35d7c9af43935d540ee1830b6779eff536009beca2dfd6064a68cb718376058`, and 775/775 Android DPC unit tests + signed release APK `versionCode 161`). Phase 6 implements `./update.sh` (`check`, approval-gated `prepare`), `./deploy.sh` (separate approval-gated deploy & schema-aware rollback), `update-engine/`, and `backup/` with mandatory controlled restore validation and zero CI/CD or auto-deployment.

**D-066 — Gate 6 Closure & PR #12 Merge Approval, 2026-12-26.** Owner approved closing Gate 6 and merging PR #12 (`feature/p6-update-backup-engine`) into `main`. Verified end-to-end on the operator VM: isolated Gate 6 smoke (`fleet-p6-smoke-1798309487`: 15/15 Python tests, read-only `./update.sh check`, Approval 1 `./update.sh prepare`, Approval 2 `./deploy.sh --initial-install`, `./backup/backup.sh` + `verify.sh`, isolated `./backup/test-restore.sh`, Approval 2 upgrade with mandatory pre-deploy backup, and schema-aware `./deploy.sh --rollback`), clean test-VM deployment rehearsal (`v4.96.0-rc1` → `v4.96.0-rc2` → live zero-edit upgrade to official `fleet-v4.96.1` returning `fleet version 4.96.1`), and full-stack official `fleet-v5.0.0` preparation (`Deployable: True`, strict 30/30 anchors across `v4.96.0`/`v5.0.0`/`v5.0.1`, canonical `info` icon across `v4.96.x`/`v5.x`, and build-tagged `router_v4.go`/`router_v5.go` adapter auto-detected by `candidate.py`). Production `deployment/compose.yaml` retains zero `--dev_license` flags and official Fleet licensing remains untouched; test-VM dev-license rehearsals use the separate opt-in override `deployment/compose-dev-license.yaml` via `--compose-override`. Official baseline pin in `tooling/composition.json` and `upstream/fleet` remains `fleet-v4.96.0` (`74050d0ebf40a13febb3b1a1d9273072a9a9a9a0`).

