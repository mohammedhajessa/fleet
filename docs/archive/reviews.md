# Archived reviews and mandates

These snapshots preserve earlier evidence and approval requests. For current authority see the [implementation plan](../../FLEET_PLATFORM_IMPLEMENTATION_PLAN.md) and [decisions](../../project-control/DECISIONS.md). Original paths and report versions remain in Git at 1840127.

## Architecture review

### Phase 1 — Gate 1 review

#### 1. Executive summary

Phase 1 design is complete for review. **Recommendation:** Fleet v4.96.0 with isolated in-process Go modules and integrated Dashboard; a separate Remote Gateway; one MySQL instance with separately administered `fleet_core`/`fleet_custom`; and official Redis for Fleet. Preserve the existing DPC v151 binary and endpoints. All 11 ADRs are proposed. This is a design deliverable, not an implementation or release approval.

#### 2. Verified findings

- Official `fleet-v4.96.0` resolves to `74050d0ebf40a13febb3b1a1d9273072a9a9a9a0`, tree `0eaee3e0aad2b1bb0749015d01bb8c738f58275b`; see [official provenance](official-baseline.md). Compound identity/enrollment, host deletion, profiles, software, UI and auth seams were checked against paths at that commit, not assumed from the old port.
- Verified selected archived `android-standalone-151-signed.apk`: manifest `com.fleet.dpc`, `151`/`1.0.0`, min/target 24/34, `FleetDeviceAdminReceiver`; SHA-256 `15d614f2c4a16856e03e051857d7455a556e0ca0ae7993b007f1ab2bdaac72d2`; signer SHA-256 `47e148bea381b77c53984d49a4241e89ed5f7c741792c8adf653825413da2272`. In-memory verification passed v2 and v3 cryptographic signatures and chunked content digests. Source/binary parity is partial; package manager/device execution was not tested.
- Official Goose allows certain out-of-order table migrations: table floor `20261014132040`; data floor `0` disables out-of-order execution. From official file lists the 28 additional table IDs relative to v4.94.1 include 20 below the recorded hypothetical old watermark, all at/above the floor. All 50 earlier historical gaps are below the official floor. The production journal and migration outcome remain unverified.

#### 3–9. Architecture, alternatives, layout, runtime, integration and data

- **Architecture recommendation and alternatives (§3–4):** [Assessment](../architecture/architecture-assessment.md). An in-process composition root reuses Fleet authentication, host lifecycle and policy/share points; a separate Custom API would add identity and distributed outcome handling before supported equivalence is proven. Accept bounded contention and review the decision if actual performance or stronger isolation demands it.
- **Proposed repository structure (§5):** [Tree](../architecture/target-repository-structure.md) with pinned upstream, custom modules/adapters/services, app-scoped patch sets, extracted custom DB migrations and existing Android organization. No separate Custom API or Dashboard Dockerfile proposed.
- **Docker (§6):** [Runtime](../architecture/runtime-architecture.md) proposes four services, conditional additional processes/caches only when proven. No version/digest or production port selection was made where operator evidence is missing.
- **Fleet integration points and patch strategy (§7–8):** [Source map](../architecture/fleet-integration-points.md) recommends one registrar plus narrow host lifecycle/auth, provider/projection and frontend entry seams. Estimate 4–6 review units; final patch count and size require reviewed diffs. Preserve official AMAPI worker, policy and license behavior. Phase 2 classifies the patches for Gate 2 review.
- **DB and migration (§9):** [Ownership](../database/database-architecture.md) and [transition](../database/migration-strategy.md). Distinct grants and journals; durable enrollment reservation/reconcile across commits, stable ID/UUID and revocation. Fresh install and legacy-data import paths differ; enforce exact journal checks and approvals. No DB changes or migration executed.

#### 10–16. Client, signing, Gateway, Dashboard, releases and security

- **v151 (§10):** [Compatibility](../android/dpc-v151-compatibility.md) and [routes](../architecture/api-contract-inventory.md) document intact enrollment, auth, heartbeat/results, schedules, APK distribution, wake/remote and file formats. The compiled label is `Assignment-To`; choose whether to accept it with the Dashboard Employee ID label or separately approve a later APK change. Working source can sustain fast polling on wake failure even with no work; require exact-v151 measurements and a release decision. Reusing the APK and adapting the backend remain the plan.
- **Production APK signing (§11):** [Signing](../android/apk-signing.md) and [production release](../android/production-release.md) cover offline key custody, re-signing without recompilation where appropriate, checksum/QR and verification, versioning/lineage, rollout cohorts, Device Owner implications and independent manual approval. Different experimental certificates are not an architecture blocker and cannot be presumed update-compatible with a future production signer.
- **Gateway and Dashboard (§12–13):** [Integration](../architecture/integration-design.md) and [diagrams](../architecture/component-diagram.md) preserve same origin using authenticated application routes, no general proxy infrastructure, private typed transport contract and independent Gateway with no SQL access. Split stream queues; maintain embedded Fleet UI, session/auth and narrow route/host/profile mounts.
- **Manual lifecycle and recoverability (§14–15):** [Runtime/release/recovery](../architecture/runtime-architecture.md) separates check, prepare and deploy; adopt vetted offline transfer and coordinated matched schema/file/manifest backups with independent restore evidence. Image-only recovery requires proof of compatibility. No runtime operations performed.
- **Security (§16):** [Threat model](../architecture/security-architecture.md) covers least privilege, membership-aware RBAC, device credentials and media/file access, signed bytes, logging and grants. Preserve official licensing and handle historical changes only in separate authorization review. Historical notification data and client code stay intact; no new custom notification surface.

#### 17–20. Validation, decisions and open evidence

- **Validation (§17):** [Test strategy](../testing/test-strategy.md) includes fixture/installed APK parity, native/custom provider end-to-end, old-data rehearsals, deny paths and a representative 600-device load/soak with real Gateway/file/control pressure. No new app/device, runtime, migration, load or restore tests ran in Phase 1.
- **ADRs (§18):** [Decision summary](../architecture/architecture-decision-summary.md) links ADR-001 through ADR-011, all **PROPOSED**.
- **Remaining blockers (§19):** [Risks](../architecture/architecture-risk-register.md) and [project blockers](../../project-control/BLOCKERS.md) track legacy port ambiguity, actual VM/recovery/schema, deployed devices and trust, licensing authority, API-only feature use, application transport load and exact proof of v151 degraded polling.
- **Owner decisions (§20):** Approve/adjust ADRs and initial runtime shape; confirm Employee ID semantics/placement and handling of compiled wording; set release decision for sustained v151 fallback if measured; identify true target runtime and recovery/data sources; choose approved transfer and production signing custody; confirm device cohorts/legacy API use and separate licensing authorization. Approving design does not approve any of the later risky execution steps.

#### 21–24. Files, commands, verification and production

**Created:** `ARCHITECTURE.md`; all 16 `docs/phase-1/*.md` reports, two `docs/android/*.md` guides and 11 `docs/adr/ADR-*.md` records. **Updated:** `AGENTS.md`, `FLEET_PLATFORM_IMPLEMENTATION_PLAN.md`, `project-control/{DECISIONS,STATUS,WORK_LOG,BLOCKERS}.md`. No deletions. Phase 0 reports and `fleet-old-resourse/` remain intact.

**Commands and tools (§22):** Read-only legacy `git --no-optional-locks status --porcelain=v1`, `git rev-parse`, `git ls-files --stage`, `git grep -n -E`, `git show`, local `rg`/read tools, GitHub commit-scoped raw source/contents and official reference-document HTTPS requests. `python -B -` inspected APK bytes/ZIP/binary manifest/resources/DEX/embedded signer, compared migration IDs and ran the static documents audit. `node -` ran in-memory v2/v3 cryptographic content/signature and certificate binding verification; PowerShell `Get-FileHash -Algorithm SHA256` rechecked both byte-identical archive names. Node/Mermaid performed syntax checks with a temporary parser install outside the workspace. See [the work log](../../project-control/WORK_LOG.md) for the checks and outcomes.

**Original Phase 1 verification (§23), before closure review:** All required files and all 17 fields per ADR checked; 129 local file/anchor links resolved; all 17 Mermaid diagrams passed syntax parsing. The legacy distribution HEAD and staged and checked-out Fleet pin matched the recorded values, and Git status counts were unchanged (40 modified, one staged-and-dirty, 29 untracked). The eight named Phase 0 artifacts are present. Device, runtime, load, migration and restore acceptance remain pending; no `apksigner` or install test ran.

The subsequent WSL status observation differs from the original Windows counts. See [B-002](../../project-control/BLOCKERS.md).

**Production touched (§24): NO.** No source, Gitlinks, APKs/keystores, patch series, databases, containers, images, migration journals or target VM were modified. `apksigner`/`keytool` procedure is documentation only.

#### 25. Proposed next work

**Stop at Gate 1.** After the owner approves the architecture and explicitly authorizes Phase 2 — Patch and Feature Classification:

1. Use the accepted Phase 0 manifest, official v4.96.0 and approved ADRs to review each patch in its own recorded lineage under the [Phase 2 plan](reviews.md#classification-mandate). Record ID, order, SHA-256, purpose, files, feature/dependencies, database/API/security/license effects, existing tests, proposed target and required verification.
2. Map required features, contracts and data to target ownership and propose `EXTRACT`, `KEEP`, `REFACTOR`, `REPLACE`, `UPSTREAM`, `LICENSE_REVIEW` or `BLOCKED` for each input, with evidence and open questions.
3. Present the patch dispositions and feature migration map for Gate 2 owner approval. Implementation, source pinning, patch replay/retirement, APK changes, migrations and deployment require later authorization.


## Classification mandate

### Phase 2 work plan — patch and feature classification

**Authorized under D-033.** See the [Phase 2 report](reviews.md#classification-results) for completed analysis. Limit the work to read-only comparisons and review records. Do not initialize a checkout, alter a Gitlink, apply or retire patches, write application code, run migrations, change Android, build images or contact production. Keep the Gate 1 exclusions in force.

#### 1. Establish the review population

The maintainer will use the [inventory](patch-inventory.md) and [hash manifest](patch-manifest.json) to reconcile paths, sizes, digests and manifest order. Preserve a row per physical input, even for identical content. Record missing, unlisted or changed bytes as discrepancies and block affected conclusions. Preserve Phase 0 unchanged.

| Input within the legacy root | Files | Review boundary |
|---|---:|---|
| `patches/series.json` | 51 | Original slots 0001–0051 on historical base `da7f44c4…`. Flag unavailable base evidence. |
| `compatibility/baseline.json` | 9 | Additions 0052–0060. Locate their position separately for each recorded stack. |
| `compatibility/7dcab65f…/series.json` | 17 | v4.94.0, 11 replacements and six follow-ups. |
| `compatibility/7e7d17b7…/series.json` | 0 | v4.94.1 reuses v4.94.0 inputs. Check the recorded 66 entries below. |
| `compatibility/5790b6ca…/series.json` | 19 | v4.95.0, 11 replacements and eight follow-ups. |
| `compatibility/74050d0e…/series.json` | 28 | v4.96.0, 19 replacements and nine follow-ups. Verify each against its own lineage and official source. |
| **Unique paths** | **124** | **Inventory count only. No global application order.** |

Exclude archived copies, SDK patches and review diffs from the count. Cite them separately if useful. Keep recorded results distinct from plans and mark fresh replay as unperformed throughout Phase 2.

#### 2. Reconstruct lineage from records

1. Build a per-version ordered index keyed by base commit, stack, position and input path plus SHA-256. Link each replacement to its original slot, preimage and prior digest. Link follow-ups to the specific prefix they require. Distinguish reuse, replacement, additive changes, duplicates and supersession. Flag cycles, gaps and uncertain parentage.
2. Compare the v4.94.1 receipt identified by `effective_baseline_evidence.order_source` against `effective_stack.entries`, `replayed`, stack hash and recorded result tree. Expect 51 positions with replacements at 1, 4, 26, 34, 35, 38, 39, 44, 45, 50 and 51, then six follow-ups and nine additives. Retain the replaced originals as separate evidence.
3. For v4.95.0 and v4.96.0, trace each series independently. For v4.96.0 check the additional replacements at 52–59, account for slot 60 separately and reconcile the Dashboard follow-up. Investigate missing parent/prefix bindings, eight versus nine follow-ups and conflicting tree claims in `PORT.md` and the rolling-baseline report. Record unresolved ancestry under B-003. Never infer a successful port from matching file hashes.
4. Compare hashes for byte duplicates, then changed symbols, hunks, tests and resulting behavior for semantic overlap. Record remaining unique behavior for partially superseded inputs. Deduplication must preserve every original row and dependency.

#### 3. Map behavior to owners

Domain reviewers will compare each change with [official v4.96.0](official-baseline.md) at the recorded commit, using read-only source references. Record path, line or symbol and revision on both sides. Cross-check the [feature inventory](custom-feature-inventory.md), including functionality outside patches, hidden UI and unknown consumers. Use stable feature IDs for many-to-many links.

| Review area | Required evidence per feature |
|---|---|
| Ownership | User-visible behavior, current usage evidence or unknown, source inputs and hunks, target module and contract from the [dependency map](../architecture/dependency-map.md). Include unpatched Gateway, Android and operational dependencies. |
| Fleet | Registrars, middleware, host lifecycle, providers, queries, workers and activity calls. For each essential hook, show why an official API fails, minimum changed symbols, adapter owner, upgrade risk and removal condition. |
| Data | Tables, columns, journals, transactions, locks, IDs, retained artifacts, new schema owner, backfill order, reconciliation, recovery and rollback limits. |
| Dashboard | Route, component, service, permissions, search/sort/pagination, embedded assets and corresponding endpoint. Check direct API use independently of visibility. |
| Android and transport | v151 endpoint, verb, auth, payload omissions, status/error, retries, command IDs, WSS path and frames, reconnect, revocation and device fixture. Cross-link [contracts](../architecture/api-contract-inventory.md). |
| Authorization | Actor or device, team/host boundary, grants, audit, credential lifecycle and denial tests. Trace entitlement effects including slot 0042 and descendants to separate licensing review. Preserve excluded data without adding excluded features. |

#### 4. Recommend dispositions

Give each input one primary classification, rationale, confidence, dependencies and reviewer. Split mixed changes into linked behavior rows with individual recommendations. Escalate entitlement effects to `LICENSE_REVIEW` and record other blockers alongside them. Otherwise use `BLOCKED` for unresolved evidence or incompatible actions. Distinguish lineage status from the proposed treatment.

| Classification | Evidence required |
|---|---|
| `EXTRACT` | Isolated business logic, named target and contract. |
| `KEEP` | Small essential Fleet hook with no sufficient supported alternative. |
| `REFACTOR` | Coupled change requiring a smaller boundary or separated responsibilities. |
| `REPLACE` | Verified official API or extension point enabling an alternative integration. |
| `UPSTREAM` | Native behavior covers the requirement, with parity checks specified before retirement. |
| `LICENSE_REVIEW` | Entitlement impact requires a documented independent authorization decision. |
| `BLOCKED` | Missing evidence or dependency, named resolver and measurable closure condition. |

#### 5. Gate 2 deliverables and acceptance

Propose a patch ledger, ordered lineage index, bidirectional feature/module map, essential-hook register and regression matrix under `docs/phase-2/`. Create them only after authorization. Include evidence references, existing tests, missing fixtures and unresolved owner decisions.

- Maintainer reconciles 124 unique paths, six input groups, per-series counts and every recorded stack reference. Require one primary disposition per input and no unexplained omissions. Mark incomplete comparisons explicitly.
- Domain reviewers trace every required feature to an owner and patch rows or an explained non-patch origin. Require positive, denied, retry, duplicate, failure and recovery cases with expected state, observable result and acceptance threshold or named threshold owner.
- Test reviewers specify [validation](../testing/test-strategy.md) for native Fleet and AMAPI parity, enrollment and deletion races, v151 contracts, mixed Dashboard roles, wake outage at 600 devices, migration gaps and matched restore. Distinguish historical passes, planned tests and missing evidence.
- Update all four project-control records and present counts, exceptions, licensing holds and proposed dispositions for owner review. Stop at Gate 2. Classification alone cannot authorize replay, implementation, removal or deployment.


## Classification results

### Phase 2 final report

**2026-12-12 · Analysis complete · Gate 2 pending**

#### Verified findings

- Rechecked six manifests and 124 physical paths against [Phase 0](patch-manifest.json). No missing, extra or mismatched member. There are 100 distinct raw hashes. The 66-entry v4.94.1 receipt agrees with its canonical hash, predecessor chain and final tree. [Lineage and limits](../patches/lineage.md) explain why no combined 124-file sequence exists.
- Compared 1,588 file sections and 3,903 hunks across 346 paths with the official v4.96.0 tree. The [source index](../patches/source-evidence.json) identifies 121 verified blobs including supporting files. Absence and textual matches have limited meaning without behavioral tests.
- The 28 v4.96.0 inputs include 19 substitutions and nine follow-ups. No current port result is certified. The enrollment template change in CF9 goes beyond fixture updates. P60 is a distinct unresolved compatibility dependency.
- The selected v151 APK checksum matches the recorded baseline. No measured fallback cadence, production state, migration result or license authorization was established.

#### Proposed outcomes

| Primary class | Files | Interpretation |
|---|---:|---|
| REFACTOR | 77 | Separate mixed responsibilities or re-evaluate compatibility. |
| EXTRACT | 30 | Isolate behavior or preserve regression intent. |
| KEEP | 4 | Four versions of slot 04. Keep only the minimal mount behavior. |
| REPLACE | 1 | AF5 via native Android reconciliation. |
| UPSTREAM | 0 | Specific dependency and tier behavior overlaps only. |
| LICENSE_REVIEW | 7 | Slot 01 family, P36, P37 and P42. |
| BLOCKED | 5 | P05 excluded, P21 reversed, AF1/BF1/CF1 unsafe without journal evidence. |

The [human ledger](../patches/patch-ledger.md) and [machine ledger](../patches/patch-ledger.json) cover every input. Join by ID to the [manifest index](../patches/lineage.json), [effective stack](../patches/effective-stack.json) and source index. For example, C04 is a substitution for P04. The reconciled v4.94.1 input was A04. All share the I6 route concern, while the feature split assigns the remaining actions to separate tests.

#### Review sequence

1. Inspect the [feature map and extraction priorities](../patches/feature-map.md), [integration and licensing register](../architecture/integration-register.md) and [data, Dashboard and device dependencies](../architecture/dependencies.md). These are recommendations for the approved baselines.
2. Review [acceptance tests](../testing/regression-matrix.md) and [open blockers](../../project-control/BLOCKERS.md). Coverage means every input has a disposition and linked tests. Runtime equivalence remains unproved.
3. Decide the [Gate 2 questions](reviews.md#gate-2-submission) and separately consider the [Phase 3 plan](reviews.md#foundation-mandate).

Validation details are in the [work log](../../project-control/WORK_LOG.md). No implementation, patch replay, retirement, Android change, migration, production build, deployment, production access or Git mutation occurred.


## Gate 2 submission

### Gate 2 owner review

**Decision pending.** Recommend accepting the [Phase 2 classification](reviews.md#classification-results) and [feature migration map](../patches/feature-map.md) as planning inputs with the following holds. No historical stack is proposed for installation.

#### Confirmed owner constraints

Use official Fleet v4.96.0 and preserve the selected DPC v151 bytes, application ID and protocol. Prefer isolated in-process modules, embedded Dashboard, separate Gateway, separate schema ownership and prebuilt MySQL and Redis. Build only required application images. Existing signing is experimental. No production signing. D-032 defers Git activation to the independent implementation repository. CI/CD, OpenBao, separate Sandbox, reverse proxy, external network administration and Custom Notifications remain excluded.

#### Proposed decisions for approval

1. Accept the [124 dispositions](../patches/patch-ledger.md), including four slot-04 mount variants, and the staged extraction order. Preserve required behavior until corresponding [acceptance cases](../testing/regression-matrix.md) pass. No patch retirement is authorized.
2. Accept the [minimal integration boundaries](../architecture/integration-register.md) and [consistency model](../architecture/dependencies.md) for foundation design. Confirm any outstanding [ADR decisions](../architecture/architecture-decision-summary.md) individually. No separate Custom API is justified by this review.
3. Preserve official entitlement enforcement. Refer the seven licensing inputs to independent review. Keep reversed ACK behavior, proxy and historical migration overrides out of implementation.
4. Confirm the [Phase 3 foundation scope](reviews.md#foundation-mandate). Decide separately whether to authorize Phase 3 and creation of the independent sibling repository.

#### Holds carried forward

| Blockers | Required evidence or owner choice |
|---|---|
| B-002/003 | Preserve checkout drift. Require bound ancestry, CF9 and P60 treatment and one validated result before relying on a port. Clean official foundation can be considered separately. |
| B-004/005/010 | Identify deployed environment and installed signer. Confirm Assignment-To semantics, device matrix, same-origin transport and load thresholds. The 100–120 requests/s estimate for 600 devices is source-derived. |
| B-006/008 | Obtain representative schema, journals, retention and hidden/API-only requirements. Prove paired restore, revocation and orphan handling before migration. |
| B-007 | Obtain independent licensing determination before any affected reuse. |
| B-009 | Gate 2 approval and explicit Phase 3 authorization are both required before repository creation. |

**Stop at Gate 2.** Record the owner's approval or amendments, and record Phase 3 authorization separately. Neither approval implies permission for production operations, remote pushes or release.


## Foundation mandate

### Phase 3 work plan — platform foundation

> Current scope under D-035/036 supersedes the earlier Gate 2 hold and binary-only guidance below. v151 is reference evidence only. Use a fresh experimental build from imported source. No production signing or deployment.

**Planning only.** Stop at Gate 2. Record the owner's acceptance of patch dispositions and the feature migration map, then obtain explicit authorization to begin Phase 3. Neither workflow approval nor completion of analysis authorizes repository creation.

#### Work package 1 — independent repository and Git activation

This is the first work of Phase 3. Apply the [approved Git workflow](../development/git-workflow.md) exclusively to the new `fleet-platform/` sibling. The sequence below is prospective.

1. Verify and reference both owner decisions, the approved scope and assigned task IDs. Stop if either authorization is missing.
2. Resolve the intended path and inspect parent, sibling, symlink, worktree and repository boundaries. Stop on existing content or ambiguous ownership. Never repurpose the workspace root, planning pack or legacy checkout.
3. Create `fleet-platform/` and initialize an independent Git repository with `main` as its initial branch. Verify the repository root and independent Git metadata. Do not copy any historical `.git` file or directory.
4. Prepare the approved foundation and `.gitignore` before staging. Check ignored paths and staged content for credentials, keys, employee data, dumps and runtime artifacts. Review the initial atomic foundation commit, then establish `develop` from that commit. Create task branches only as needed.
5. Import approved governance, architecture, ADRs, reports, documentation and implementation plans from the planning pack through explicit file selection. Preserve historical phase labels, decision dates and evidence references. Review links, provenance and sanitized contents before the documentation commit. Never tag Phases 0–2 retroactively.
6. Verify the [official baseline](official-baseline.md). Configure `upstream/fleet` from `https://github.com/fleetdm/fleet.git` at tag `fleet-v4.96.0`, commit `74050d0ebf40a13febb3b1a1d9273072a9a9a9a0`, tree `0eaee3e0aad2b1bb0749015d01bb8c738f58275b`. Stop on any mismatch. Review `.gitmodules` and the mode-160000 Gitlink in a separate pin commit. Leave upstream clean and immutable.
7. Record each task, commit, test or inspection result, reviewer and approval in the implementation project. Verify review-before-merge, feature isolation, milestone eligibility and independent release manifest traceability. Keep project remotes, pushes, CI/CD and deployment inactive.

Suggested atomic subjects are `chore(project): initialize platform repository`, `docs(architecture): import approved architecture decisions` and `build(upstream): pin official Fleet v4.96.0`. Add the assigned task trailer to each.

##### Exit evidence

Record the independent repository root, actual branches and commit IDs, reviewed import inventory, ignored-file checks, verified upstream URL, commit, tree and Gitlink, and unchanged source repositories. Confirm that there are no fabricated tags, private project remotes or leaked artifacts. Resolve discrepancies before moving to foundation code.

#### Work packages after repository activation

Complete P3-01 above first. Every package requires an isolated task, reviewed atomic commits, tests tied to the exact revision and an updated blocker record. Use synthetic fixtures. Stop affected work on boundary drift. The [feature map](../patches/feature-map.md), [register](../architecture/integration-register.md) and [test cases](../testing/regression-matrix.md) define scope. These foundation tests cannot certify the later runtime cases.

| Task and prerequisites | Deliverable and reviewer | Acceptance evidence |
|---|---|---|
| P3-02 after 01 | Platform establishes module paths, composition manifest and isolated worktree rules. Record Go import constraints and Dashboard asset boundaries. | Verify pin before and after a clean composition dry run. Reject upstream writes, path escapes, cyclic imports, undeclared patch inputs and generated artifacts in Git. |
| P3-03 after 02 | Security defines typed configuration, dependency injection, cancellation, redacted logging and operator versus device identity context. | Synthetic invalid configuration, missing credentials, cross-team action, stale grant and log-capture tests fail safely. No global entitlement edits. |
| P3-04 after 03 | Fleet reviewer specifies I1–I7 adapter interfaces for startup, authorization, authoritative host resolution, provider targeting, activity, queries and transport. | Compile interfaces with fakes. Demonstrate dependency direction, deny ambiguous host identity, preserve native contracts and reject duplicate registration. Defer feature mounts. |
| P3-05 after 03–04 | DBA defines independent pools, migration namespaces, operation states, outbox, fencing, reconciliation and recovery manifest contracts. | Simulate partial failure, lost reply, duplicate reservation, delete race, below-floor gap and mismatched restore. Reject cross-owner writes. No real migration or data import. |
| P3-06 after 04–05 | Android, Dashboard and Gateway reviewers establish sanitized contract fixtures and test harnesses for v151, AMAPI, embedded navigation and fixed WS paths. | Check missing versus false fields, UUID correlation, native route precedence, origin and revocation contracts. Identify assumptions awaiting device trials. No APK changes. |
| P3-07 after 02–06 | QA consolidates baseline tests and dependency checks. Maintainer verifies imports, provenance and clean upstream state. | Publish reviewed task → commit → test manifest, unresolved exceptions, recovery instructions and Phase 4 wave proposal. Repeat checks from clean inputs. |

If a foundation check fails, stop promotion, preserve evidence and isolate the failing task for review. Keep the last reviewed foundation available. No legacy replay, feature extraction, production image build, deployment, remote publishing or CI/CD activation is part of these packages.

#### Gate 3 review

Present foundation changes, integration boundaries, tests and open risks for owner review. Only after approval may an annotated `gate-3-approved` tag identify that exact existing revision. No release or production action follows automatically.


## Initial Gate 3 submission

### Gate 3 owner review

**2026-12-12 · Foundation submitted for approval**

Gate 2 authorized foundation work and an experimental Android build. The independent repository is on feature/platform-foundation. Review is pending. No merge, milestone tag, push or deployment has occurred. The local project and Fleet submodule have no configured Git remotes. The public source URL is recorded in .gitmodules.

#### Recommendation

Accept the foundation for future incremental extraction subject to [open holds](../../project-control/BLOCKERS.md). Keep the four-service design with customized Fleet and embedded Dashboard, independent Remote Gateway, official MySQL and Redis. No application image, live route, migration or production service was introduced. The first hook remains a guarded registration contract. Native entitlements are unchanged.

#### Revision and verification evidence

Each commit has a Task trailer. See `git log --reverse --format='%h %s %b'` on this branch. Automated checks and local source inspection are complete. Independent code review and owner approval remain pending.

| Task | Revisions | Verified result |
|---|---|---|
| P3-01 | 07ad662, 7c613f0, e363ba4 | Independent root and ignore checks, imported decisions, reports and skills. Official fleet-v4.96.0 tag, commit, tree, fsck and mode-160000 Gitlink agree. Four native packages passed. |
| P3-02 | acdcb22, 71c3be9 | Explicit overlay and dependency checks. Fleet owns server/platform, so the isolated custom module stages at server/fleetcustom. No legacy patches. |
| P3-03 | 4ae0904 | Typed config, timeout, cancellation, operator/device authorization and redacted audit tests passed. |
| P3-04 | 94eb1e7 | Fake adapters exercised provider separation, duplicate registration, stale and ambiguous identity. Scoped projection, activity and transport ports compile. |
| P3-05 | 5a12d74 | Separate pool, account and journal requirements, simulated lost reply, duplicate reservation, revocation fence, historical gap and mismatched restore rejection passed. |
| P3-06 | 0454f50, 1feb4b6, 46162c0, 1821462, 04b3e47, 8534a59 | 220 Android source files imported. Only versionCode changed. Protocol and route fixtures, offline signing and APK checks passed. [Build details](../android/build.md) and [manifest](../android/android-release-manifest.json). |
| P3-07 | Tested 04b3e473f2e1c4d948783c4df84122bfb5061a69 | Seven Python tests passed. Four custom Go packages passed independently and in a disposable Fleet checkout. Clean archive repeat passed dependency checks, tests, formatting and vet with 88.6% aggregate statement coverage. Later commits add evidence and documentation. |

#### Reproduction and limits

- Follow [foundation checks](../../README.md#foundation-checks). Verified Gitlink `74050d0ebf40a13febb3b1a1d9273072a9a9a9a0`, tree `0eaee3e0aad2b1bb0749015d01bb8c738f58275b`. Native smoke command in a clean source archive was `go test -mod=readonly -count=1 ./pkg/rawjson ./pkg/str ./pkg/secure ./server/contexts/token`. No full Fleet or frontend build was performed.
- Go 1.27.3 linux/amd64 archive SHA-256 `65efbc80fdc1fa2cd2631cad5b481777a68e8725f34e89f50fc6ac714e379b40`. Verified backend tree `b9014f65d3c1f5319b62a0eea1b321c18c7b9618`. Overlay index SHA-256 `d6fe7e53e99d84950d599cf72d6cfd29fbc265a25efbb9ee29d5740105b3f8b4`. Composed tests ran with GOPROXY off. Pin and clean-state checks passed before and after. The isolated archive repeat used `go test -count=1 -coverpkg=./... -coverprofile=coverage.out ./...` and `go tool cover -func=coverage.out` in custom/backend.
- Debug and release each passed 758 JVM tests. Both lint runs had zero errors and 43 warnings. Instrumentation compiled offline. Experimental v152 changes certificate and explicitly uses system trust. No physical device testing, in-place upgrade, live AMAPI, real WSS or load qualification. The 600-device estimate remains unmeasured.
- The [classification holds](../architecture/integration-register.md) remain. No reliance on conflicting historical port claims. Simulations do not establish transactional safety, interoperability or matched production restore.

#### Decision requested

Review the isolated source layout, trust and signing limits, contracts, unresolved evidence and [Phase 4 proposal](../../FLEET_PLATFORM_IMPLEMENTATION_PLAN.md#phase-4--incremental-feature-extraction). Approve or amend Gate 3 for the submitted revision. Authorize Phase 4 separately. No tag before approval and no automatic deployment.
