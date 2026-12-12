# Fleet Platform — Architecture and Implementation Plan

**Status** — Gate 2 approved. D-035 and D-036 supersede earlier Git and APK instructions throughout this plan and imported historical reports. Phase 3 includes a fresh experimental build from android-dpc/. v151 is reference only. Stop at Gate 3.
**Audience:** Coding agents, maintainers, reviewers, and operators.  
**Objective:** Reorganize the existing customized Fleet project into a maintainable platform while preserving all required behavior, production data, device enrollment, and Android DPC compatibility.

## 1. Executive Summary

Build a custom management platform on top of the official Fleet source.

The platform must:

1. Keep official Fleet as a pinned Git submodule.
2. Move custom business logic into isolated modules and services.
3. Keep Fleet Core changes minimal, explicit, and reviewable.
4. Separate Fleet-owned data from custom-platform data.
5. Preserve current behavior, device identity, enrollment, and DPC upgrade compatibility.
6. Run required components on one target VM using Docker Compose.
7. Use official prebuilt images for standard infrastructure where appropriate and custom images only for application components that require customization.
8. Use a manual Fleet update lifecycle with two approvals: preparation approval and separate production deployment approval.
9. Keep GitLab CI/CD completely out of current scope.
10. Do not create a separate Fleet Sandbox deployment.
11. Exclude reverse proxy, Nginx, DNS, firewall, NAT, and external network administration.
12. Do not implement custom Notifications.
13. Do not remove any required existing feature until an equivalent replacement is implemented and verified.

This is a controlled architectural refactoring, not a rewrite from scratch.

### Mandatory baseline for the first release

The owner selected official Fleet **v4.96.0** for the initial architecture and release:

| Field | Verified value |
|---|---|
| Official Git URL | `https://github.com/fleetdm/fleet.git` |
| Release tag | `fleet-v4.96.0` |
| Commit | `74050d0ebf40a13febb3b1a1d9273072a9a9a9a0` |
| Git tree | `0eaee3e0aad2b1bb0749015d01bb8c738f58275b` |

Phase 0 records public provenance without changing source. After inventory and architecture review and approval, pin the new platform's `upstream/fleet` Gitlink to that exact commit and verify the checked-out tree. Use `fleet-old-resourse/` (including v4.94.1 and historical v4.96.0 ports) for feature discovery, dependency analysis and preservation evidence. Compare each required behavior with official v4.96.0, use supported upstream equivalents where proven, extract custom logic, and retain only essential Fleet integration patches. Do not adopt a legacy patched tree or blindly replay the full series. Future upgrades follow the manual workflow in §10.

## 2. Source of Truth and Repository Discovery

Before changing anything, inspect the actual repository. Do not rely only on summaries, remembered patch counts, or assumed paths.

Record:

- Repository branch and commit.
- `.gitmodules` and the Fleet submodule Gitlink.
- Official Fleet version, commit, and tree hash.
- Existing patch series, order, hashes, descriptions, and affected files.
- Existing custom backend/frontend source.
- Android DPC application ID, signing configuration references, version code, build variants, and SDK settings.
- Docker Compose files, Dockerfiles, image tags/digests, volumes, networks, and environment variables.
- Fleet/custom database schemas and migration history.
- Existing update, deploy, backup, restore, and rollback scripts.
- Current production runtime topology, without changing it.

If a Fleet submodule is uninitialized, verify `.gitmodules` and the Gitlink. An empty submodule directory is not evidence that official source is missing. In Phase 0, verify source identity using existing local objects and read-only public metadata; defer initialization to approved post-review work.

Never invent source facts. Mark unverified values `UNKNOWN` and create a blocker.

## 3. Mandatory Agent Rules

### 3.1 Preserve progress

At the start of every session, read:

1. `AGENTS.md`
2. `FLEET_PLATFORM_IMPLEMENTATION_PLAN.md`
3. `project-control/DECISIONS.md`
4. `project-control/STATUS.md`
5. `project-control/WORK_LOG.md`
6. `project-control/BLOCKERS.md`
7. Relevant skills under `skills/`

At the end of every task:

- Update `STATUS.md`.
- Append to `WORK_LOG.md`.
- Update `BLOCKERS.md`.
- Update `DECISIONS.md` if a decision was made.
- Record files changed, commands run, actual test results, risks, and the exact next task.
- Never claim a test, backup, restore, or deployment succeeded without evidence.

If interrupted, leave a precise checkpoint. Do not repeat destructive operations blindly.

### 3.2 Scope boundaries

**In scope:**

- Official Fleet integration.
- Custom backend modules, adapters, and contracts.
- Android DPC and its backend integration.
- Remote management and Remote Gateway.
- File management and APK management.
- Existing custom policies and schedules.
- Device status and monitoring required by the platform.
- Fleet/custom database separation.
- Docker Compose runtime on one VM.
- Local/manual build and tests.
- Manual update, release preparation, deployment, backup, restore, and rollback.
- Technical documentation.

**Explicitly out of scope:**

- GitLab CI/CD, Runners, Pipelines, or GitLab Registry integration.
- Automated deployment triggered by Git pushes or tags.
- OpenBao and external secrets-management integrations.
- A separate Fleet Sandbox deployment or parallel Fleet VM.
- Nginx/reverse proxy implementation or administration.
- DNS, firewall, NAT, routing, or external network administration.
- Custom Notifications module, API, tables, or workers.
- Kubernetes.
- Turning every module into a microservice.
- Unrequested new features.

Do not implement deferred work “for future readiness.”

### 3.3 Production safety

The agent must not:

- Run `docker compose down -v`.
- Delete or recreate production volumes.
- Run production migrations without an approved plan and verified backup.
- Change device IDs, enrollment identifiers, package IDs, APK signing identity, or signing keys without an approved migration plan.
- Replace a production database with an empty database.
- Perform bulk re-enrollment.
- Deploy without the second manual approval.
- Treat restoring old images as a complete rollback after an incompatible schema migration.
- Commit credentials, private keys, signing keys, tokens, or production secrets.

### 3.4 Change discipline

- Inspect before modifying.
- Make small, reviewable changes.
- Preserve a recoverable baseline before moving or rewriting code.
- Use strict patch replay; do not force failed patches through with automatic three-way merge.
- Stop on patch conflicts, migration failures, contract failures, or unexplained regressions.
- Do not delete a currently used feature before an equivalent replacement passes regression tests.
- Verify Fleet APIs and extension points against the pinned source; do not assume they exist.
- Do not couple custom modules directly to Fleet internal packages or Fleet SQL tables unless a documented, reviewed exception is approved.

## 4. Approved Architectural Direction

### 4.1 Architecture style

Use a **Modular Hybrid Fleet Platform**:

- Fleet remains responsible for official Fleet functionality.
- Custom business logic is organized into isolated modules.
- Stable contracts define communication between modules.
- Adapters isolate dependencies on Fleet.
- Only the minimum integration hook required by Fleet remains in Fleet Core.
- Remote Gateway is a separately deployable runtime component.
- Other custom modules remain in a modular backend process unless a measurable operational reason requires another service.
- Do not create microservices merely because a feature has its own directory.

### 4.2 Architecture decision that must be resolved from source evidence

[ADR-001](docs/adr/ADR-001.md) recommends Option A for Gate 1 review based on the verified v4.96.0 source and the legacy integration evidence. Runtime and compatibility still require validation. The evaluated options are:

**Option A — In-process registration:** Custom packages are compiled into the customized Fleet binary and registered through one small composition-root call. This most closely matches the requested “isolated feature files, one main registration call” approach.

**Option B — Separate Custom API process:** Custom modules run in a separate backend process and communicate with Fleet through supported APIs/contracts. This provides stronger process isolation but may require more API, authentication, and deployment integration.

Do not silently choose or mix both patterns. The Remote Gateway remains independently deployable. A worker may reuse the backend image with a different command if supported. Do not create a separate worker image without a demonstrated need.

### 4.3 Data ownership

Use two logically separate MySQL databases:

- `fleet_core`: owned and migrated only by Fleet.
- `fleet_custom`: owned and migrated only by the custom platform.

Rules:

- Separate database users and least-privilege grants.
- Custom migrations never run through Fleet's migration engine.
- Fleet migrations never alter custom tables.
- No cross-database foreign keys.
- Store Fleet identifiers as external references in custom tables.
- Use API/adapters or durable events for cross-system interactions.
- Do not write directly into Fleet tables from custom modules.
- Use idempotent event handling and an outbox pattern where reliable cross-system delivery is required.
- Keep any Custom Redis/ephemeral workload separate from Fleet Redis; provision an independent cache only when measured need warrants it.
- Durable commands must not exist only in Redis.

### 4.4 Durable commands and Remote connectivity

- Persist a command in `fleet_custom` before sending a wake signal.
- A wake signal is a notification, not the command store.
- Lost WebSocket or wake signals must not lose commands.
- Devices must retrieve pending commands after reconnecting.
- Use command IDs, idempotency, expiry, state transitions, and audit records.
- Separate control-plane traffic from bulk file transfer where possible.
- Apply bounded concurrency, backpressure, timeouts, and transfer limits.
- File transfer must not starve heartbeat, commands, or remote-control traffic.

## 5. Functional Scope

| Module | Responsibility |
|---|---|
| `android` | Enrollment, device records, heartbeat, inventory, commands, management state |
| `remote` | Remote sessions, control requests, session lifecycle, authorization |
| `file-management` | File browsing, transfer requests, upload/download state |
| `apk-management` | APK artifacts, metadata, distribution, installation requests/results |
| `policies` | Custom policy orchestration and existing profile schedules |
| `monitoring` | Device status, last-seen, owner state, operational health, audit data |

Do not add `notifications`.

### Android DPC requirements to preserve

- Adopt the existing **Android DPC v151 APK** as the initial baseline; reuse exact development/test bytes documented in [v151 compatibility](docs/phase-1/dpc-v151-compatibility.md). Preserve its app ID, admin receiver, identity and protocol. Preserve existing source organization; adapt the backend rather than rebuilding the APK by default.
- Enrollment requests **Employee ID only**; do not ask for employee name. Preserve `assignment_to` and existing values. The v151 APK's English `Assignment-To` prompt is a known limitation; do not rename that resource without separate owner approval.
- Enrollment prompt text remains English.
- Employee ID remains visible in the agreed Dashboard location.
- Preserve Device Owner enrollment and management behavior.
- Preserve current kiosk/dedicated-device behavior and supported restrictions.
- Preserve status distinctions: Online, Offline, Owner Role Lost, Unknown.
- Preserve last-seen time, expected management mode, and latest observed Device Owner state.
- Experimental signers are accepted for development and testing without permanent retention. Document production signing before employee distribution. No key generation, signing, rebuild or Android modification is authorized during this review. Verify package signer lineage, versionCode and Device Owner compatibility for installed cohorts. Preserve in-place compatibility where proven; do not assume a differently signed APK can update an installed package. See [APK signing](docs/android/apk-signing.md) and [production release](docs/android/production-release.md).
- Validate Android API-level and OEM differences; do not assume all policies behave identically.
- Never expose signing keys or credentials.

### Device communication targets

These are agreed targets to validate against the current implementation:

| Operation | Target |
|---|---|
| Normal heartbeat | 60 seconds |
| Fast mode | 5 seconds only when work is pending |
| Full inventory | Every 15 minutes |
| Jitter | Required to spread requests |
| Managed scale | Approximately 600 devices |

Measure actual request rates, queue depth, database load, WebSocket count, concurrent remote sessions, and file-transfer impact. Avoid synchronized heartbeat bursts.

v151 compatibility evidence and the target policy differ during unhealthy wake. The backend must not claim it can enforce a slower idle cadence against a client that caps the interval on its own. Confirm exact binary behavior; meeting the strict target may require a separately approved Android change or explicit initial-release compatibility decision. No client rebuild or update is authorized by Phase 1.

## 6. Final Repository Structure

Create directories when files are ready to move or implement; do not create empty folders mechanically.

```text
fleet-platform/
│
├── AGENTS.md
├── FLEET_PLATFORM_IMPLEMENTATION_PLAN.md
├── README.md
├── ARCHITECTURE.md
├── CONTRIBUTING.md
├── .gitignore
├── .gitmodules
├── update.sh                         # Thin manual update-engine entry point
├── deploy.sh                         # Manual production deployment entry point
│
├── project-control/
│   ├── DECISIONS.md
│   ├── STATUS.md
│   ├── WORK_LOG.md
│   └── BLOCKERS.md
│
├── upstream/
│   └── fleet/                         # Official Fleet Git submodule, pinned commit
│
├── custom/
│   ├── backend/
│   │   ├── modules/
│   │   │   ├── android/
│   │   │   ├── remote/
│   │   │   ├── file-management/
│   │   │   ├── apk-management/
│   │   │   ├── policies/
│   │   │   └── monitoring/
│   │   ├── adapters/
│   │   │   ├── fleet/
│   │   │   ├── identity/
│   │   │   └── authorization/
│   │   ├── contracts/
│   │   └── app/
│   ├── services/
│   │   └── remote-gateway/
│   └── dashboard/
│
├── patches/
│   ├── integration/
│   ├── essential/
│   ├── compatibility/
│   ├── licensing-review/
│   ├── series.yaml
│   └── patch-manifest.yaml
│
├── android-dpc/                      # Preserve existing project organization
│
├── database/
│   ├── custom/
│   │   ├── migrations/
│   │   ├── schema/
│   │   ├── seeds/
│   │   └── fixtures/
│   └── test/
│
├── deployment/
│   ├── compose.yaml
│   ├── docker/
│   │   ├── fleet.Dockerfile
│   │   └── remote-gateway.Dockerfile
│   ├── configs/
│   │   ├── fleet/
│   │   ├── custom-backend/
│   │   ├── remote-gateway/
│   │   ├── mysql/
│   │   └── redis/
│   └── .env.example
│
├── update-engine/
│   ├── discovery/
│   │   ├── check-release.sh
│   │   └── release-info.sh
│   ├── preparation/
│   │   ├── prepare.sh
│   │   ├── fetch-source.sh
│   │   └── create-worktree.sh
│   ├── patches/
│   │   ├── replay.sh
│   │   ├── verify.sh
│   │   └── compatibility-check.sh
│   ├── build/
│   │   ├── build-images.sh
│   │   └── package-release.sh
│   ├── validation/
│   │   ├── validate-build.sh
│   │   ├── validate-tests.sh
│   │   ├── validate-migrations.sh
│   │   └── validate-release.sh
│   ├── deployment/
│   │   ├── preflight.sh
│   │   └── post-deploy-check.sh
│   ├── rollback/
│   │   └── rollback.sh
│   ├── approvals/
│   ├── manifests/
│   └── reports/
│
├── backup/
│   ├── scripts/
│   │   ├── backup-mysql.sh
│   │   ├── backup-files.sh
│   │   └── restore.sh
│   └── validation/
│
├── monitoring/
│   ├── healthchecks/
│   ├── metrics/
│   ├── dashboards/
│   └── log-config/
│
├── tests/
│   ├── unit/
│   ├── integration/
│   ├── contracts/
│   ├── e2e/
│   ├── compatibility/
│   ├── migration/
│   ├── security/
│   ├── upgrade/
│   └── load/
│
├── docs/
│   ├── architecture/
│   │   ├── overview.md
│   │   ├── component-diagram.md
│   │   ├── database-architecture.md
│   │   └── integration-design.md
│   ├── development/
│   │   ├── git-workflow.md
│   │   ├── module-development.md
│   │   ├── patch-guidelines.md
│   │   └── coding-standards.md
│   ├── adr/
│   ├── phase-0/
│   ├── phase-1/
│   ├── phase-2-work-plan.md
│   ├── phase-2/
│   │   └── phase-3-work-plan.md
│   ├── android/
│   │   ├── dpc-architecture.md
│   │   ├── enrollment.md
│   │   ├── apk-signing.md
│   │   ├── production-release.md
│   │   └── device-communication.md
│   ├── installation.md
│   ├── configuration.md
│   ├── operations.md
│   ├── backup-restore.md
│   └── upgrade-rollback.md
│
└── skills/
    ├── README.md
    ├── fleet-upstream-management/SKILL.md
    ├── patch-audit-and-replay/SKILL.md
    ├── modular-backend-architecture/SKILL.md
    ├── android-dpc-engineering/SKILL.md
    ├── docker-compose-production/SKILL.md
    ├── database-ownership-and-migrations/SKILL.md
    ├── remote-gateway-reliability/SKILL.md
    ├── security-engineering/SKILL.md
    ├── testing-and-regression/SKILL.md
    ├── manual-release-and-rollback/SKILL.md
    └── backup-and-restore/SKILL.md
```

### Directory ownership

| Path | Responsibility |
|---|---|
| `upstream/` | Official Fleet source only |
| `custom/backend/modules/` | Custom domain/business logic |
| `custom/backend/adapters/` | Integration with Fleet, identity, and authorization boundaries |
| `custom/backend/contracts/` | Stable request, response, event, and interface contracts |
| `custom/services/remote-gateway/` | WebSocket, wake signaling, and remote transport |
| `custom/dashboard/` | Custom UI features |
| `patches/` | Minimal changes applied to official Fleet source |
| `android-dpc/` | Android Device Policy Controller application |
| `database/custom/` | Custom schema and migrations only |
| `deployment/` | Docker Compose, Dockerfiles, and runtime configuration |
| `update-engine/` | Manual source update, patch replay, build, validation, and deployment orchestration |
| `backup/` | Backup, restore, and restore validation |
| `monitoring/` | Application health, metrics, and log configuration |
| `tests/` | Cross-component and system-level tests |
| `docs/` | Architecture, development, Android, and operational documentation |
| `skills/` | Reusable coding-agent instructions |

Do not store live data, backups, secrets, generated images, or production artifacts in Git.

## 7. Docker Images and Runtime

### Image policy

| Component | Strategy |
|---|---|
| Fleet | Custom image built from pinned official Fleet source plus reviewed integration changes |
| Custom backend | Compiled into Fleet |
| Remote Gateway | Custom image built from its own source |
| Worker | Bounded tasks within Fleet |
| MySQL | Official prebuilt image, pinned to an approved version/digest |
| Redis Fleet | Official prebuilt image, pinned |
| Android DPC | Existing approved v151 APK; separate future production signing, no runtime image |
| Dashboard | Prefer integration with the existing Dashboard build/delivery path; no separate image unless required |

Never use `latest` in production. Pin approved versions and immutable digests.

### Build location

Build images in a controlled, reproducible build environment using pinned source and dependencies. This may be a trusted developer/build machine. Transfer the exact tested image artifacts to the target VM or pull them from an approved registry if one is later selected.

Do not require building from source on the production VM for every release.

The production VM is the actual target runtime and the place for final post-deployment verification. “No Sandbox” means no separate full Fleet Sandbox deployment or parallel Fleet runtime. It does not prohibit local unit tests, isolated source worktrees, or temporary test dependencies.

### Compose services

The Gate 1 proposal has four long-lived services on one VM. Build only `fleet` (modules, embedded Dashboard and bounded workers) and `remote-gateway`. Use official prebuilt `mysql` and `redis-fleet`. A separate Custom API requires a verified technical requirement and revised ADR approval.

Do not create a container for every module. Do not include Nginx or reverse proxy services.

### Persistence and network boundaries

- Use Docker named volumes or explicit persistent host paths.
- Keep production data outside the Git working tree.
- Do not publish MySQL or Redis publicly.
- Keep internal services on private Docker networks.
- Document required inbound application ports for the infrastructure team; do not configure external routing or firewall rules.
- Add health checks and resource limits where supported and measured.
- Use non-root containers where compatible.
- Keep secrets out of committed Compose files.

## 8. Licensing and Entitlement Handling

Licensing changes are a separate review area, not a general-purpose custom feature.

- Preserve historical patch records for audit.
- Compare each licensing patch against the pinned official Fleet implementation.
- Keep official license validation and Premium entitlement checks intact unless a different arrangement is explicitly authorized.
- Do not implement or expand a mechanism that grants paid Fleet entitlements without valid authorization.
- Do not use custom-platform entitlements to impersonate Fleet Premium.
- Custom features should have their own authorization/entitlement model, independent of Fleet Premium checks.
- Any patch that changes license tier, limits, expiration, or entitlement claims remains blocked pending documented authorization and explicit owner approval.
- Determine the exact status of each existing licensing patch from its actual diff and applicable licensing terms. Do not infer permission merely because a patch existed in a previous build.

## 9. Patch Inventory and Classification

Inventory every actual patch individually. Do not assume the previous patch count is current.

Required fields:

- Patch ID and order.
- Summary and purpose.
- Files changed.
- Feature affected and whether currently used.
- Dependencies on Fleet internals.
- Database/API impact.
- Security and licensing impact.
- Existing tests.
- Target classification.
- Evidence and decision.
- Historical receipt and replay status per stack. Mark fresh replay as unperformed in Phase 2.

Classifications:

| Classification | Meaning |
|---|---|
| `EXTRACT` | Move feature logic into a custom module |
| `KEEP` | Keep a minimal Fleet Core patch because no supported alternative is currently available |
| `REFACTOR` | Reduce coupling or patch size |
| `REPLACE` | Replace with an official API/extension point |
| `UPSTREAM` | Feature now exists in official Fleet; retire patch after validation |
| `LICENSE_REVIEW` | Requires separate licensing/entitlement review |
| `BLOCKED` | Cannot proceed safely until a dependency or decision is resolved |

A patch is not removable merely because it looks redundant. Prove equivalent behavior and regression-test it.

## 10. Manual Update Engine — No CI/CD

GitLab CI/CD is out of scope. The update engine is a manually operated local tool.

### User-facing commands

```bash
./update.sh check
./update.sh prepare --version <fleet-version>
./deploy.sh --release <release-id>
```

The root scripts may delegate to `update-engine/`.

### `check`

`./update.sh check`:

- Reads installed Fleet version and pinned commit.
- Checks official Fleet releases/tags.
- Compares installed and available versions.
- Retrieves release metadata/notes.
- Produces an impact report for patches, custom modules, APIs, schema, licensing, and Android compatibility.
- Does not change the checked-out source, submodule pointer, working tree, database, Docker containers, or production state.
- Does not run automatically in the background.

### Approval 1 — Prepare

Only after explicit owner approval:

```bash
./update.sh prepare --version <fleet-version>
```

Preparation:

1. Fetch exact official source revision.
2. Create an isolated Git worktree/build directory.
3. Pin the new official commit.
4. Replay required patches strictly.
5. Stop on patch conflicts.
6. Build custom components.
7. Run tests and compatibility checks.
8. Validate Fleet and custom migrations.
9. Produce immutable image artifacts.
10. Generate release manifest and reports.

An isolated Git worktree is a source/build safety mechanism, not a separate Sandbox Fleet deployment.

### Release candidate artifacts

Each prepared release must include:

- `release-manifest.yaml`
- Official Fleet version, commit, and tree.
- Custom source commit.
- Patch series and hashes.
- Image tags and digests.
- Android DPC build identity/version where relevant.
- Fleet and custom schema/migration identifiers.
- Build report.
- Test report.
- Security review report.
- Compatibility report.
- Deployment plan.
- Backup and rollback plan.
- Known issues and blockers.

Do not mark a release deployable if mandatory tests failed or required review is incomplete.

### Approval 2 — Deploy

Only after separate explicit approval:

1. Verify the exact release manifest and image digests.
2. Verify disk space and service health.
3. Verify a recent backup and restore-validation evidence.
4. Confirm maintenance window and operational impact.
5. Confirm migration compatibility and rollback constraints.
6. Confirm Android DPC compatibility and whether an APK update is required.
7. Back up `fleet_core`, `fleet_custom`, and persistent artifacts.
8. Validate backup artifacts.
9. Run Fleet migrations using Fleet's migration process.
10. Run custom migrations using the custom migration process.
11. Deploy exact approved images with Docker Compose.
12. Run health checks and post-deployment functional checks on the real target VM.
13. Record the deployed release manifest and results.

Do not deploy automatically after preparation.

### Rollback

Rollback must consider previous image digests, Compose configuration, Fleet DB, custom DB, persistent artifacts, migration compatibility, and DPC protocol compatibility.

Never assume image rollback alone is safe after a schema change. Restore matching database and persistent data snapshots when required and approved.

## 11. Backup, Restore, and Data Safety

Treat the following as a consistent recovery set:

- `fleet_core`.
- `fleet_custom`.
- APK artifacts.
- Uploaded/managed files.
- Required application configuration (secrets handled securely).
- Release manifest and image digests.

Requirements:

- Backup creation.
- Integrity verification.
- Restore procedure.
- Restore validation.
- Retention policy.
- Off-VM copy procedure.
- Recovery-point and recovery-time objectives documented with the owner.

A backup script is not complete until a restore test succeeds in a controlled test target. This does not require a separate Fleet Sandbox deployment.

## 12. Monitoring and Operational Health

Monitor application components only. Do not build a new SOC or external network monitoring system as part of this project.

Minimum signals:

- Fleet API health.
- Custom backend health, if separate.
- Remote Gateway health and active WebSocket count.
- MySQL availability, connections, latency, and storage.
- Redis availability and memory.
- Worker liveness and queue depth.
- Pending command count and age.
- Heartbeat processing rate and latency.
- Inventory processing.
- File transfer throughput, failures, and concurrency.
- Remote session count and failures.
- Container restarts and resource use.
- Device last-seen and management state.

Logs must not expose credentials, tokens, private keys, or sensitive file contents.

## 13. Testing Strategy

No GitLab CI/CD is required. Tests are run manually through local scripts and documented commands.

Test layers:

1. Unit tests.
2. Contract tests.
3. Integration tests.
4. End-to-end tests.
5. Android build, lint, and device tests.
6. Migration/upgrade tests.
7. Security tests.
8. Load and resilience tests.

Test success, failure, timeout, retry, duplicate, and reconnect paths.

Load scenarios must include:

- 60-second normal heartbeat with jitter.
- 5-second fast mode only for devices with pending work.
- 15-minute inventory.
- Reconnect bursts.
- Commands during reconnect.
- Concurrent remote sessions.
- Concurrent file transfers.
- Database and Redis saturation behavior.

Measure actual rates and resource use. Do not claim support for 600 devices solely from theoretical estimates.

A temporary test database/container is allowed for automated tests. It is not a separate Fleet Sandbox deployment.

## 14. Implementation Phases and Gates

### Phase 0 — Repository and Environment Inventory

Read-only inspection, except for creating inventory documents, updating project-control records and making owner-requested baseline governance updates. Verify the official v4.96.0 release tag, commit and tree without changing the existing source checkout or Gitlinks.

Inspect:

- Git state and submodules.
- Official Fleet baseline.
- Every patch and its hash/order.
- Custom backend/frontend files.
- Android DPC project.
- Docker Compose, images, volumes, ports, and runtime settings.
- Fleet/custom database schemas and migrations.
- Update/backup/restore/rollback scripts.
- Current production architecture.

Deliver:

- `docs/phase-0/current-state.md` (including official source provenance)
- `docs/phase-0/patch-inventory.md`
- `docs/phase-0/custom-feature-inventory.md`
- `docs/phase-0/current-dpc-inventory.md`
- `docs/phase-0/current-runtime-inventory.md`
- Updated project-control files.

**Gate 0:** Accepted by the owner, with unresolved evidence retained. Phase 1 design only was approved.

### Phase 1 — Target Architecture and ADRs

Compare in-process vs separate Custom API on official v4.96.0 source and recommend one for owner approval. Define contracts/adapters, DB ownership and migration/recovery, Dashboard and Gateway, exact v151 compatibility and production signing process, runtime/transfer plans and licensing review.

Deliver [`ARCHITECTURE.md`](ARCHITECTURE.md), the [Phase 1 documentation](docs/phase-1/phase-1-final-report.md), Android signing/release guides, diagrams and [ADR-001 through ADR-011](docs/phase-1/architecture-decision-summary.md) as proposed. `fleet-old-resourse/` and Phase 0 evidence remain intact. This phase authorizes documentation only, including read-only official source and local artifact inspection.

**Gate 1:** The owner has authorized Phase 2 analysis and classification. Preserve the recorded status of individual ADRs. Phase 2 classifies the patches and features; it does not authorize implementation, patch retirement, submodule pinning, APK changes or production access.

### Phase 2 — Patch and Feature Classification

Follow the [Phase 2 work plan](docs/phase-2-work-plan.md). Classify every patch within its own lineage and map every custom feature against official v4.96.0. Identify verified upstream equivalents, extraction candidates and essential integration hooks, along with Fleet-internal dependencies, DB coupling, tests and licensing implications.

Preserve Git state across the planning workspace and historical repositories. Allow read-only lineage inspection. No initialization, configuration changes, branches, commits, tags, remotes, pushes or Gitlink updates. Keep the implementation directory absent.

**Gate 2:** Present patch dispositions and the feature migration map. Stop for owner approval and separate explicit Phase 3 authorization.

### Phase 3 — Platform foundation

1. **Independent repository and Git activation first.** Verify both approvals and repository boundaries before creating `fleet-platform/`. Follow the [Phase 3 work plan](docs/phase-2/phase-3-work-plan.md) to initialize Git, establish branches, import approved records, configure exclusions, pin official Fleet v4.96.0 and verify atomic commit and test traceability. Apply the [complete workflow](docs/development/git-workflow.md) exclusively there. Never copy historical Git metadata or backfill Phase 0–2 tags.
2. **Foundation and contracts.** Create module contracts, Fleet adapters, custom DB migration ownership, shared configuration, logging and authorization context, and baseline tests.

**Gate 3:** Present repository provenance and passing foundation and contract tests for owner approval. Only then may the approved revision receive an annotated milestone tag.

### Phase 4 — Incremental Feature Extraction

Suggested order, adjusted to actual dependencies:

1. Custom database foundation.
2. Android management backend.
3. Device status and monitoring.
4. Durable commands and command delivery.
5. Remote sessions and Gateway integration.
6. File management.
7. APK management.
8. Custom policies and schedules.
9. Dashboard integration.

For each feature: record current behavior, identify dependencies, implement isolated module, add contracts/migrations/tests, run regression tests, then retire old patch only after proving equivalent behavior.

**Gate 4:** Every migrated feature passes acceptance tests before dependent work proceeds.

### Phase 5 — Docker Runtime

Finalize process boundaries, create only required Dockerfiles, pin official MySQL/Redis images, build Fleet/custom images, configure persistent volumes, internal networks, health checks, resource limits, and secrets.

**Gate 5:** Compose validates, images build reproducibly, data persists, health checks pass.

### Phase 6 — Manual Update Engine

Implement `check`, approval-gated `prepare`, strict patch replay, build/validation, release manifests, separate approval-gated deployment, backup checks, and rollback.

**Gate 6:** Preparation can run without changing production; deployment requires separate explicit approval.

### Phase 7 — Production VM Deployment and Validation

Verify VM capacity and Docker runtime, validate backups, deploy approved release, run migrations, verify services and devices, and perform controlled load tests.

**Gate 7:** Production acceptance criteria are met and owner approves completion.

### Phase 8 — Operational Handover

Deliver installation, configuration, operations, backup/restore, update/rollback, troubleshooting, diagrams, inventories, known limitations, and recovery procedures.

## 15. Definition of Done

- [ ] Official Fleet source is pinned and never directly edited.
- [ ] Initial release uses official `fleet-v4.96.0` with the exact commit and tree recorded above.
- [ ] Every existing patch is inventoried and classified.
- [ ] Every required custom feature has an owning module or documented essential patch.
- [ ] No required feature was silently removed.
- [ ] Custom modules do not directly write Fleet-owned tables.
- [ ] Fleet and custom schemas have separate migration ownership.
- [ ] Cross-component contracts are documented and tested.
- [ ] Remote commands are durable before wake signaling.
- [ ] Lost wake/WebSocket does not lose commands.
- [ ] File transfer does not starve control traffic.
- [ ] Employee-ID-only enrollment behavior is preserved.
- [ ] DPC package/signing/upgrade compatibility is preserved.
- [ ] Device status distinguishes online, offline, owner-role-lost, and unknown.
- [ ] No custom Notifications module was introduced.
- [ ] Docker Compose runs required services on one VM.
- [ ] No reverse proxy or external network component was added to project scope.
- [ ] Production data is on persistent volumes/paths.
- [ ] Backup and restore procedures have been tested.
- [ ] `update.sh check` is read-only with respect to source and production.
- [ ] `prepare` requires approval and does not deploy.
- [ ] `deploy` requires separate approval.
- [ ] Rollback accounts for database and persistent data changes.
- [ ] No GitLab CI/CD was introduced.
- [ ] Load and regression evidence exists for the approximately 600-device target.
- [ ] Documentation and project-control files are current.

## 16. Required Final Reporting Format

At each phase, report:

1. Phase and task completed.
2. Files created/modified/deleted.
3. Existing behavior preserved.
4. Patches extracted/kept/replaced/blocked.
5. Commands executed.
6. Tests executed and exact results.
7. Database changes and migration status.
8. Security and licensing implications.
9. Risks and unresolved blockers.
10. Whether production was touched (must be `NO` unless separately approved).
11. Next recommended task.
12. Any approval required.

Never report completion without evidence.

## 17. Active assignment

Follow the [foundation plan](docs/phase-2/phase-3-work-plan.md) with D-035/036. Validate the official baseline before customization. Maintain four services and all existing licensing holds. No deployment.
