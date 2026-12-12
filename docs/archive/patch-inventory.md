# Phase 0 — Patch inventory

## What exists and what was applied

**124 source patch files:** 60 numbered files in `fleet-old-resourse/patches/` plus 64 compatibility files. Byte-for-byte SHA-256 verification matched the manifests for all 124, with no missing or unlisted patch files in these directories. [Machine-readable evidence](patch-manifest.json) pins and links the per-file hash sources and exact ordered replay receipt rather than duplicating mutable copies. None of the following is a newly applied patch.

| Line | Files and exact order reference | Replay evidence |
|---|---|---|
| Historical original | `patches/series.json`: slots 0001–0051, in manifest order; paper trail includes original commit, SHA-256, feature groups, file blobs and suites | Original base `da7f44c4…` is unavailable in the local shallow clone. Historical record only for that base. |
| Working baseline additives | `compatibility/baseline.json`: 0052–0060 in list order; nine files are untracked at distribution level | All nine in the local v4.94.1 replay receipt after the six compatibility follow-ups. |
| v4.94.0 plan (`7dcab65f…`) | 17 files: 11 replacements and six ordered follow-ups; see its `series.json` | Official tag/commit verified through public metadata, official tree `ebda5536b78f56786dc7545e8a6c24f6d94149bf`. Matched bytes/slot predecessor references. Its patch files are also reused by v4.94.1; this is not reproduction of the v4.94.0 build. |
| v4.94.1 (`7e7d17b7…`) | No local `.patch` files under its directory. Its manifest verifies `reuse_inputs` for v4.94.0. Effective order: slots 1–51 (11 replaced), six follow-ups, then slots 52–60 | Local receipt and Git chain verify **66 entries**, final tree `3581cdec039730eaa0ec3c4415e58b5d97cec33f`. 49 numbered originals applied as-is. Replaced original slots: **1, 4, 26, 34, 35, 38, 39, 44, 45, 50, 51**. Receipt records original failure and applied replacement for each. |
| v4.95.0 (`5790b6ca…`) | 19 files: the same 11 replacement slots, plus eight follow-ups. Exact preimage references, file hashes, order and rationale in the target `series.json`. | Historical release-port input; official tag/commit verified through public metadata, official tree `abfdb49dc1deebbbef5f0fa0f04dcec85887a6d1`. No fresh replay. Plan does not bind to the current effective stack. |
| v4.96.0 (`74050d0e…`) | 28 files: the same 11 replacement slots plus 52–59, and nine follow-ups. Nine files (eight security ports and the Dashboard follow-up) are untracked; `series.json` and `PORT.md` have working edits. | Manifest hashes match the files. Plan lacks the `parent_stack_sha256` and inherited prefix/predecessor binding required by current inherited-stack preparation. `PORT.md` gives `8f298a34…` and says eight follow-ups; the working manifest has nine and the rolling-baseline task reports a different tree `60181f3a…`. Current exact candidate tree, validation and approval are UNKNOWN. No fresh replay. |

The local v4.94.1 receipt's `effective_stack.entries` paths, byte hashes and order were checked against its `replayed` rows and the files, and the canonical JSON hash of the stack is `ef3745c6f669d120b9a42e8f9506be2f9ae2ceda32db89aa7ea3dd2a8e5dcfd2`. The recorded custom commit objectively has this tree and 66 first-parent commits over the official object. This checks retained evidence; it does not rerun or certify strict replay from every recorded target.

### Archived copies and draft diffs

The 124 count is for the source series and compatibility inputs. A recursive `.state/` check found **334 archived/test fixture `.patch` copies** whose basenames and bytes correspond to the enumerated series inputs, and nine race-runtime patches bundled in the Go toolchain scratch directory. Neither set adds an operator-selectable Fleet slot. The following `.diff` artifacts are retained in `.state/android-v1-validation/tmp/v4941-evidence/`. They have no manifest application order; treat them as drafts/comparators and do not replay them.

| Draft path relative to `v4941-evidence/` | Behavior area / related numbered slots |
|---|---|
| `all-security-go-jose-step-mod-review.diff` | Intermediate JOSE dependency graph; 0056 |
| `completion-deb-size-review.diff` | DEB package read/size comparison; 0055 |
| `completion-go-compat-review.diff` | Draft compatible Go module selections; 0052 |
| `completion-go-review-consideration.diff` | Earlier unapproved Go module selections; 0052 |
| `completion-yarn-review-consideration.diff` | Earlier Dashboard dependency/lock draft; 0053 |
| `integrated-openpgp-v86-review.diff` | OpenPGP implementation and tests comparison; 0054 |
| `integrated-test-tmp/remaining/54.diff` | Rehearsal diff around OpenPGP; 0054 |
| `integrated-test-tmp/remaining/55.diff` | Rehearsal diff around DEB support; 0055 |

These are not new production features. Retest behavior, resolved dependency graphs and built artifacts on official v4.96.0 before proposing any portability change. `.state/android-v1-validation/tmp/phase1-evidence/` and `v4941-evidence/REPORT.md` contain historical advisory/selection/SBOM rationale, including superseded attempts and unresolved observations; they do not establish current security clearance.

## Numbered slots: purpose, ownership, impact and regressions

Numbers identify the only `patches/fleet-NNNN-*.patch` for that slot; file names and SHA-256 are in the linked manifests. Leading affected paths/subsystems are shown below. `paths/tests` are counts from patch diff headers; “tests” here means paths containing `test` or `spec`, a navigation hint rather than a test-run result. The exact changed paths for each input are its `diff --git` headers (for example, `git apply --numstat patches/fleet-0045-30b10698a7.patch`, which prints paths without applying). Exact original/replacement file names and inherited order are in the above manifests and receipt.

Dispositions are **Phase 0 proposals**. `EXTRACT` concerns business logic; the [feature inventory](custom-feature-inventory.md) identifies likely Fleet hooks and contracts to retain. `REFACTOR` includes consolidating behavior or tests after equivalence proof; it does not authorize removal. `BASE` means present or accounted for in the recorded v4.94.1 stack; actual live use is UNKNOWN for all rows unless an explicitly historical or hidden surface is described. `HIST` denotes a superseded/reverted or development-only change. No replacement is recommended as already supported upstream without test evidence.

| Slot | Paths/tests | Behavior and principal affected paths (including DB/API or security when applicable) | Status / candidate disposition; regression focus |
|---|---:|---|---|
| 0001 | 122/25 | Broad starting import: DPC API/types/SQL+migrations, hosts/provider, software/profile adapters, OPA, cron, Gateway, Dashboard, historical license changes; `cmd/fleet`, `server/mdm/android`, `server/datastore/mysql`, `frontend`, `ee` | BASE via port; `REFACTOR` split domains and wiring. License portions `LICENSE_REVIEW`. Cover provisioning, authorization, DB lifecycle, cross-provider behavior, remote/file/command contracts. |
| 0002 | 5/1 | Dashboard remote client, binary frame worker/coordinate mapping | BASE `EXTRACT`; decode frames, coordinate transform and malformed input. |
| 0003 | 13/1 | `RemoteSession` screen UI and worker bundling, SPA route/assets | BASE `EXTRACT`; route mounting, emitted worker and browser playback. |
| 0004 | 5/0 | `HostDetailsPage`/actions remote entry and capability labels | BASE via port `KEEP` minimal host entry candidate; role/capability navigation. |
| 0005 | 1/0 | `cmd/fleet-dev-proxy` developer ingress shim | HIST `BLOCKED` target ingress is out of scope; preserve same-origin contract through approved boundary, smoke test transport. |
| 0006 | 2/1 | `remote/gateway.go` unknown session token rejection | BASE `EXTRACT`; unknown/expired/revoked credential rejection. |
| 0007 | 2/1 | `RemoteSession` gets host ID from router | BASE `EXTRACT`; direct navigation/reload and correct host selection. |
| 0008 | 3/1 | `RemoteSession` and MySQL session start/state repair | BASE `EXTRACT`; authorized start, usable saved state and UI errors. |
| 0009 | 8/3 | DB session state, Gateway lifecycle and browser same-origin URL | BASE `EXTRACT`; transition consistency, same-origin sockets behind Fleet, reconnect. |
| 0010 | 3/1 | Gateway control endpoint and connection ownership | BASE `EXTRACT`; independent control/video connection closure and actual mux routing. |
| 0011 | 1/0 | `.gitignore` development-generated remote chunk | HIST `REFACTOR`; compiled asset consistency, no requirement to retain generated artifact. |
| 0012 | 7/3 | DPC remote service/DB and UI report capture failure and allow deliberate stop | BASE `EXTRACT`; terminal slot release, errors, authorization, stop acknowledgement. |
| 0013 | 5/2 | Remote migration/datastore/Gateway allow revoked token columns to be NULL | BASE `KEEP` exact historical DDL behavior; regression for nullable hashes and revoked access. |
| 0014 | 2/1 | MySQL session UUID in guarded transition | BASE `EXTRACT`; atomic compare-and-set must affect only intended session. |
| 0015 | 2/1 | Gateway cleanup, device text relay, transition claims | BASE `EXTRACT`; retire finished sessions, relay messages and concurrent claims. |
| 0016 | 6/3 | Stale connecting session reclaim across DB/service/Gateway | BASE `EXTRACT`; timeout, reconnect races and replacement. |
| 0017 | 2/1 | Dashboard rejoin and truthful stop state | BASE `EXTRACT`; reload, live rejoin and failed stop. |
| 0018 | 2/0 | Browser clicks, session listing and quality switching | BASE `EXTRACT`; interaction and selected vs actual quality. |
| 0019 | 4/1 | Dashboard pointer drags mapped into touch gestures | BASE `EXTRACT`; press/move/up, bounds and rotation. |
| 0020 | 9/4 | Remote keyboard and pointer fidelity; client/relay wire changes | BASE `EXTRACT`; Unicode input, frame staleness and pointer accuracy. |
| 0021 | 5/2 | Input/capture timing experiment across viewer and relay | HIST explicitly reverted by 0022; `REFACTOR` retain history and regression of stable behavior. |
| 0022 | 5/2 | Revert of 0021 following remote regression | BASE `REFACTOR`; net behavior governs migration, test view/control at reconnect and under transfer. |
| 0023 | 3/2 | Signed config-update template and AMAPI import/Pub/Sub enrollment fixtures | BASE `REFACTOR`; signed handoff, one host identity, partial enrollment. |
| 0024 | 4/3 | `server/fleet/android_keyguard.go` and provider/consumer keyguard contract tests | BASE `EXTRACT` keep provider mapping; keyguard schema and unsupported settings. |
| 0025 | 4/4 | Brave/browser and package coexistence fixtures in Fleet/DPC services | BASE `REFACTOR` keep tests; preference verification and package conflict handling. |
| 0026 | 88/29 | Cross-feature import: config signer/template, browser/kiosk policies, file grants/requests/relay, APK migrations and software projection, Dashboard and Fleet composition | BASE via port; `REFACTOR` split by module. File/APK/host auth, signed transition, SQL history, AMAPI coexistence and kiosk recovery. |
| 0027 | 3/0 | File Explorer transfer progress/queue and SPA template | BASE `EXTRACT`; cancellation/retry, progress and emitted asset references. |
| 0028 | 1/0 | `20261013000000_AddAndroidDPCFileAudit.go` historical DDL | BASE `KEEP` recorded migration; old schema restore and audit retention. |
| 0029 | 3/2 | File Explorer state and DPC profile verification/heartbeat command tests | BASE `REFACTOR`; file state serialization and checksum-bound profile results. |
| 0030 | 1/0 | Kiosk styles in `DpcDeviceApps` | BASE `EXTRACT`; owned recovery layout and hidden new start. |
| 0031 | 1/0 | Dashboard `dpc_file_grants.ts` grant client | BASE `EXTRACT`; confirm scoped, expiring grants and transport integration. |
| 0032 | 2/1 | DPC all-files-access action and File Explorer cache regression | BASE `EXTRACT`; host RBAC/device capability and cache consistency. |
| 0033 | 21/10 | File protocol, history/resume/ZIP/metrics, config styles, SQL parser generated asset, DPC MySQL retry wrapper | BASE `REFACTOR`; preserve file streaming/cancel/resume and audit; isolate generated assets and transaction behavior. |
| 0034 | 10/5 | `customDistribution` and host UI visibility hide notification/kiosk-start/passcode surfaces, retaining owned kiosk exit | BASE via port `KEEP` visibility and recovery boundary until owner confirms legacy usage. |
| 0035 | 3/3 | Hidden notification and disposable migration chain coverage | BASE via port `REFACTOR`; carry history and visibility tests forward. |
| 0036 | 6/3 | Restore official license validation, server tier predicates, authenticated Premium routes with tests | BASE `LICENSE_REVIEW`; preserve official validation/auth, review postimages with 0042. |
| 0037 | 2/1 | Restore official Dashboard license-tier helpers | BASE `LICENSE_REVIEW`; verify authenticated free/paid Dashboard gates. |
| 0038 | 1/1 | MySQL host deletion notification cleanup fixture | BASE via port `KEEP` data-lifecycle test; retain records/cleanup policy until owner decision. |
| 0039 | 13/5 | Independent DPC APK catalog route, views, upload/details and authorization-oriented UI | BASE via port `EXTRACT`; authorized standalone catalog vs Fleet entitlement, no regressions in uploads/assignments. |
| 0040 | 2/2 | Disposable MySQL datastore fixture using separate test service | BASE `REFACTOR`; isolated DB migration and projection suite. |
| 0041 | 4/2 | Custom catalog workflow; bind legacy notification deletion to preview in UI | BASE, notification UI hidden by 0044; `REFACTOR` keep catalog, document notification compatibility only. |
| 0042 | 2/1 | `ee/server/licensing` empty-key entitlement change | BASE `LICENSE_REVIEW` / `BLOCKED` for adoption pending authorization. Negative free/invalid/expired and valid authorized cases. |
| 0043 | 2/1 | DPC QR `handler.go` config matches Device Owner receiver | BASE `KEEP` provisioning hook until equivalent. QR, APK hash, package/admin identity. |
| 0044 | 7/3 | Host UI removal of notification, kiosk-start and passcode entry points; owned recovery retained | BASE via port `KEEP` visibility contract. Check direct/API vs visible surfaces and owned exit. |
| 0045 | 23/5 | Unique `assignment_to` SQL/index/enrollment/host API, Dashboard columns and editing | BASE via port `EXTRACT` domain; retain host projection/identity integration. Duplicate/case, both enrollment modes, existing NULL values/search and role tests. |
| 0046 | 11/4 | Per-host app override and Library install, durable SQL command/assignment logic | BASE `EXTRACT`; effective inherited policy by host, no changes to other hosts, retries. |
| 0047 | 9/2 | Acknowledged compact inventory, legacy full-payload fallback, reduced DB writes | BASE `EXTRACT`; checksum/presence/null semantics, omitted data and reconnect. |
| 0048 | 4/1 | Device-authenticated Gateway wake with SQL work detection independent of durable delivery | BASE `EXTRACT`; token lifecycle, restart, lost wake, duplicate-safe result flow and load. |
| 0049 | 6/3 | Custom `factoryResetDisabled` profile schema, DPC verification | BASE `EXTRACT`; Fleet profile-provider validation hook until alternate proven. |
| 0050 | 24/8 | Reset policies, heartbeat capabilities and network inventory, Dashboard last seen/ownership | BASE via port `EXTRACT`; Fleet host/MDM projection, partial/stale reports and OEM policy behavior. |
| 0051 | 22/6 | Profile schedule JSON/editor/parser, DPC schedule plan/result, Fleet profiles API | BASE via port `EXTRACT` scheduling, likely Fleet profile and UI entry hooks. DST/clock, overlap, mode, old client and edit/reapply. |
| 0052 | 2/0 | Go dependency and checksum floors, `go.mod`/`go.sum` | BASE `KEEP` until equivalent upstream graph and full builds/scans. |
| 0053 | 2/0 | Dashboard package and Yarn lock security refresh | BASE `KEEP`; frozen install, bundle/Jest and advisory review. |
| 0054 | 22/4 | Replace deprecated OpenPGP across server/update/feeds and tests | BASE `REFACTOR`; signature verification compatibility, positive and negative fixtures, dependency scope. |
| 0055 | 3/1 | In-tree DEB archive read path and fixtures | BASE `REFACTOR`; valid/invalid/bounded package parsing and parity. |
| 0056 | 7/3 | JOSE v4 and Smallstep consumer migration | BASE `KEEP` pending equivalent token/certificate contract and security tests. |
| 0057 | 2/0 | Legacy Docker module removal from selected Go graph | BASE `KEEP`; audit resolved graph and test/build artifacts, not just manifest. |
| 0058 | 4/1 | Drop old browser crypto polyfills from ESLint resolver | BASE `KEEP`; resolver test, type checking and webpack parity. |
| 0059 | 2/1 | Preserve AMAPI policy scope and constraints across SDK change | BASE `KEEP` compatibility; provider contract and disallowed fields. |
| 0060 | 1/0 | Explicit Android policy update mask excludes newly surfaced SDK fields | BASE `KEEP` compatibility; exact update mask and AMAPI policy reconciliation. |

## Compatibility patches by slot and follow-up

Each listed variant is a distinct file in its target directory. The per-target `series.json` provides names, SHA-256, replacement slot, original digest and rationale; the replacements inherit the parent row's feature, test expectations and usage boundary. Their preliminary category is compatibility `KEEP`/`REFACTOR` until the pinned-source contract is established; they are not extra product features. The ordered follow-ups below correspond to source/test changes in the listed packages; new replay is not authorized by this audit.

| Input | Targets | Effect / checks |
|---|---|---|
| `port-0001` | 4.94.0, 4.95.0, 4.96.0 | Integrate the broad DPC import with the respective Fleet service/router/store/Android worker. Later ports retain new AMAPI reconciliation/default policies. Includes historical entitlement passages; see licensing. |
| `port-0004`, `port-0026` | All three | Host page entry/capability; cross-feature config signer, app projection, files, Android profiles and tests. |
| `port-0034`, `port-0035`, `port-0038`, `port-0039`, `port-0044`, `port-0045`, `port-0050`, `port-0051` | All three | Target edits to hidden surfaces, migration/cleanup tests, separate catalog, assignment/host status and profile editor. Verify route/permission parity, consumed host fields, correct DB journal and profile semantics. |
| `port-0052` through `port-0059` | 4.96.0 only | Release-specific Go/Yarn locks, OpenPGP/DEB/JOSE consumers, Docker removal, frontend resolver and Android SDK policy scoping; 0060 stays original in the working source description. Review source plus resolved dependency/runtime evidence. |
| `append-reviewed-history` | All three; first follow-up | `cmd/fleet/prepare.go`, Goose/migration adapter and exact lab backfill history; use matching starting schema, journal, partial-DDL failure handling. |
| `append-profile-fixture`, `append-mobile-heartbeats`, `append-android-enum-fixture` | All three; next in this order | Profile API fixture, provider-specific heartbeat and AMAPI regression, enum fixture isolation. |
| `append-android-version-fallback`, `append-reset-policy-fixture` | 4.94.0 (and reused by 4.94.1); next in this order | App reconciliation retains team install policy on fallback version; reset schema fixture adapts to optional profile metadata. |
| `append-reset-policy-fixture`, `append-android-app-reconcile`, `append-backend-fixtures`, `append-relay-test` | 4.95.0, 4.96.0; next in this order | Reset metadata fixture, required Play Store apps in upstream reconciler, backend API/signature fixtures, actual Gateway write concurrency regression. |
| `dashboard-tests` | 4.96.0 only; ninth follow-up | DPC fallback enrollment handoff and correct Dashboard session/MFA fixtures. Verify template/render precedence and upstream test coverage. |

## Licensing review

The historical 0001 changes intersect Fleet entitlement checks as well as custom feature wiring; restoration patches 0036/0037 address `ee/server/licensing`, `server/fleet/app.go`, `PremiumRoutes` and Dashboard permission helpers. Slot 0042 later changes empty-license behavior again. Its source is present in the **effective** v4.94.1 tree; runtime key presence, entitlement and owner authorization are UNKNOWN. The legacy updater's protected-slot rule does not constitute licensing authorization or supersede the agent-pack requirement. Keep those bytes as history; review 0001 (and the relevant ports), 0036, 0037 and 0042 separately, compare effective behavior to the official source, and keep the custom APK/Android roles separate from Fleet paid entitlement. Preserve user/session checks and test free, authorized paid, malformed/invalid/expired-key and custom-role cases. No implementation disposition is approved at Gate 0.
