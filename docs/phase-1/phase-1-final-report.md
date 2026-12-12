# Phase 1 — Gate 1 review

## 1. Executive summary

Phase 1 design is complete for review. **Recommendation:** Fleet v4.96.0 with isolated in-process Go modules and integrated Dashboard; a separate Remote Gateway; one MySQL instance with separately administered `fleet_core`/`fleet_custom`; and official Redis for Fleet. Preserve the existing DPC v151 binary and endpoints. All 11 ADRs are proposed. This is a design deliverable, not an implementation or release approval.

## 2. Verified findings

- Official `fleet-v4.96.0` resolves to `74050d0ebf40a13febb3b1a1d9273072a9a9a9a0`, tree `0eaee3e0aad2b1bb0749015d01bb8c738f58275b`; see [official provenance](../phase-0/official-baseline.md). Compound identity/enrollment, host deletion, profiles, software, UI and auth seams were checked against paths at that commit, not assumed from the old port.
- Verified selected archived `android-standalone-151-signed.apk`: manifest `com.fleet.dpc`, `151`/`1.0.0`, min/target 24/34, `FleetDeviceAdminReceiver`; SHA-256 `15d614f2c4a16856e03e051857d7455a556e0ca0ae7993b007f1ab2bdaac72d2`; signer SHA-256 `47e148bea381b77c53984d49a4241e89ed5f7c741792c8adf653825413da2272`. In-memory verification passed v2 and v3 cryptographic signatures and chunked content digests. Source/binary parity is partial; package manager/device execution was not tested.
- Official Goose allows certain out-of-order table migrations: table floor `20261014132040`; data floor `0` disables out-of-order execution. From official file lists the 28 additional table IDs relative to v4.94.1 include 20 below the recorded hypothetical old watermark, all at/above the floor. All 50 earlier historical gaps are below the official floor. The production journal and migration outcome remain unverified.

## 3–9. Architecture, alternatives, layout, runtime, integration and data

- **Architecture recommendation and alternatives (§3–4):** [Assessment](architecture-assessment.md). An in-process composition root reuses Fleet authentication, host lifecycle and policy/share points; a separate Custom API would add identity and distributed outcome handling before supported equivalence is proven. Accept bounded contention and review the decision if actual performance or stronger isolation demands it.
- **Proposed repository structure (§5):** [Tree](target-repository-structure.md) with pinned upstream, custom modules/adapters/services, app-scoped patch sets, extracted custom DB migrations and existing Android organization. No separate Custom API or Dashboard Dockerfile proposed.
- **Docker (§6):** [Runtime](runtime-architecture.md) proposes four services, conditional additional processes/caches only when proven. No version/digest or production port selection was made where operator evidence is missing.
- **Fleet integration points and patch strategy (§7–8):** [Source map](fleet-integration-points.md) recommends one registrar plus narrow host lifecycle/auth, provider/projection and frontend entry seams. Estimate 4–6 review units; final patch count and size require reviewed diffs. Preserve official AMAPI worker, policy and license behavior. Phase 2 classifies the patches for Gate 2 review.
- **DB and migration (§9):** [Ownership](database-architecture.md) and [transition](migration-strategy.md). Distinct grants and journals; durable enrollment reservation/reconcile across commits, stable ID/UUID and revocation. Fresh install and legacy-data import paths differ; enforce exact journal checks and approvals. No DB changes or migration executed.

## 10–16. Client, signing, Gateway, Dashboard, releases and security

- **v151 (§10):** [Compatibility](dpc-v151-compatibility.md) and [routes](api-contract-inventory.md) document intact enrollment, auth, heartbeat/results, schedules, APK distribution, wake/remote and file formats. The compiled label is `Assignment-To`; choose whether to accept it with the Dashboard Employee ID label or separately approve a later APK change. Working source can sustain fast polling on wake failure even with no work; require exact-v151 measurements and a release decision. Reusing the APK and adapting the backend remain the plan.
- **Production APK signing (§11):** [Signing](../android/apk-signing.md) and [production release](../android/production-release.md) cover offline key custody, re-signing without recompilation where appropriate, checksum/QR and verification, versioning/lineage, rollout cohorts, Device Owner implications and independent manual approval. Different experimental certificates are not an architecture blocker and cannot be presumed update-compatible with a future production signer.
- **Gateway and Dashboard (§12–13):** [Integration](integration-design.md) and [diagrams](component-diagram.md) preserve same origin using authenticated application routes, no general proxy infrastructure, private typed transport contract and independent Gateway with no SQL access. Split stream queues; maintain embedded Fleet UI, session/auth and narrow route/host/profile mounts.
- **Manual lifecycle and recoverability (§14–15):** [Runtime/release/recovery](runtime-architecture.md) separates check, prepare and deploy; adopt vetted offline transfer and coordinated matched schema/file/manifest backups with independent restore evidence. Image-only recovery requires proof of compatibility. No runtime operations performed.
- **Security (§16):** [Threat model](security-architecture.md) covers least privilege, membership-aware RBAC, device credentials and media/file access, signed bytes, logging and grants. Preserve official licensing and handle historical changes only in separate authorization review. Historical notification data and client code stay intact; no new custom notification surface.

## 17–20. Validation, decisions and open evidence

- **Validation (§17):** [Test strategy](test-strategy.md) includes fixture/installed APK parity, native/custom provider end-to-end, old-data rehearsals, deny paths and a representative 600-device load/soak with real Gateway/file/control pressure. No new app/device, runtime, migration, load or restore tests ran in Phase 1.
- **ADRs (§18):** [Decision summary](architecture-decision-summary.md) links ADR-001 through ADR-011, all **PROPOSED**.
- **Remaining blockers (§19):** [Risks](architecture-risk-register.md) and [project blockers](../../project-control/BLOCKERS.md) track legacy port ambiguity, actual VM/recovery/schema, deployed devices and trust, licensing authority, API-only feature use, application transport load and exact proof of v151 degraded polling.
- **Owner decisions (§20):** Approve/adjust ADRs and initial runtime shape; confirm Employee ID semantics/placement and handling of compiled wording; set release decision for sustained v151 fallback if measured; identify true target runtime and recovery/data sources; choose approved transfer and production signing custody; confirm device cohorts/legacy API use and separate licensing authorization. Approving design does not approve any of the later risky execution steps.

## 21–24. Files, commands, verification and production

**Created:** `ARCHITECTURE.md`; all 16 `docs/phase-1/*.md` reports, two `docs/android/*.md` guides and 11 `docs/adr/ADR-*.md` records. **Updated:** `AGENTS.md`, `FLEET_PLATFORM_IMPLEMENTATION_PLAN.md`, `project-control/{DECISIONS,STATUS,WORK_LOG,BLOCKERS}.md`. No deletions. Phase 0 reports and `fleet-old-resourse/` remain intact.

**Commands and tools (§22):** Read-only legacy `git --no-optional-locks status --porcelain=v1`, `git rev-parse`, `git ls-files --stage`, `git grep -n -E`, `git show`, local `rg`/read tools, GitHub commit-scoped raw source/contents and official reference-document HTTPS requests. `python -B -` inspected APK bytes/ZIP/binary manifest/resources/DEX/embedded signer, compared migration IDs and ran the static documents audit. `node -` ran in-memory v2/v3 cryptographic content/signature and certificate binding verification; PowerShell `Get-FileHash -Algorithm SHA256` rechecked both byte-identical archive names. Node/Mermaid performed syntax checks with a temporary parser install outside the workspace. See [the work log](../../project-control/WORK_LOG.md) for the checks and outcomes.

**Original Phase 1 verification (§23), before closure review:** All required files and all 17 fields per ADR checked; 129 local file/anchor links resolved; all 17 Mermaid diagrams passed syntax parsing. The legacy distribution HEAD and staged and checked-out Fleet pin matched the recorded values, and Git status counts were unchanged (40 modified, one staged-and-dirty, 29 untracked). The eight named Phase 0 artifacts are present. Device, runtime, load, migration and restore acceptance remain pending; no `apksigner` or install test ran.

The subsequent WSL status observation differs from the original Windows counts. See [B-002](../../project-control/BLOCKERS.md).

**Production touched (§24): NO.** No source, Gitlinks, APKs/keystores, patch series, databases, containers, images, migration journals or target VM were modified. `apksigner`/`keytool` procedure is documentation only.

## 25. Proposed next work

**Stop at Gate 1.** After the owner approves the architecture and explicitly authorizes Phase 2 — Patch and Feature Classification:

1. Use the accepted Phase 0 manifest, official v4.96.0 and approved ADRs to review each patch in its own recorded lineage under the [Phase 2 plan](../phase-2-work-plan.md). Record ID, order, SHA-256, purpose, files, feature/dependencies, database/API/security/license effects, existing tests, proposed target and required verification.
2. Map required features, contracts and data to target ownership and propose `EXTRACT`, `KEEP`, `REFACTOR`, `REPLACE`, `UPSTREAM`, `LICENSE_REVIEW` or `BLOCKED` for each input, with evidence and open questions.
3. Present the patch dispositions and feature migration map for Gate 2 owner approval. Implementation, source pinning, patch replay/retirement, APK changes, migrations and deployment require later authorization.
