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
