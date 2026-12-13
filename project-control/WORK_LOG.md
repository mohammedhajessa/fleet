# Work Log

Append one entry for every meaningful task. Do not rewrite or remove previous entries.

## Entry Template

### YYYY-MM-DD — <task>

- **Phase:**
- **Objective:**
- **Files inspected:**
- **Files created/modified/deleted:**
- **Commands executed:**
- **Tests executed:**
- **Results:**
- **Production touched:** No / Yes (approval reference required)
- **Risks or blockers:**
- **Next exact task:**

### 2026-12-12 — Phase 0 workspace inventory and official baseline verification

- **Phase:** 0 — read-only workspace/source audit; awaiting Gate 0 review. The owner selected official Fleet v4.96.0 during the audit (D-024).
- **Files inspected:** Agent pack governance and all 11 applicable local skills; legacy Git and submodule metadata/object trees; all numbered and compatibility patches/manifests; Fleet startup, Dashboard/provider registration, datastore/migrations, Gateway, Android Gradle/source/tests; Compose/Dockerfiles and package locks; release/backup/restore scripts and runbooks; selected private-state validation/replay/build metadata and lab backup schema/counts without quoting private data. Public v4.96.0 GitHub release/ref/commit/tree and commit-scoped source paths.
- **Files created:** `docs/phase-0/{current-state,official-baseline,patch-inventory,custom-feature-inventory,current-dpc-inventory,current-runtime-inventory,database-inventory}.md` and `docs/phase-0/patch-manifest.json`.
- **Files modified:** `AGENTS.md`, `FLEET_PLATFORM_IMPLEMENTATION_PLAN.md`, `project-control/{DECISIONS,STATUS,WORK_LOG,BLOCKERS}.md`. No files deleted. All writes are within `fleet-platform-agent-pack/`.
- **Commands executed:** Read-only `git --no-optional-locks status`, `git log`, `git rev-parse`, `git ls-files --stage`, `git ls-tree`, `git submodule status --recursive`, `git cat-file`, `git for-each-ref`, `git rev-list`, `git diff`, `git show`, `rg`, and `git -c credential.helper= ls-remote --tags https://github.com/fleetdm/fleet.git 'refs/tags/fleet-v4.96.0' 'refs/tags/fleet-v4.96.0^{}'`; read-only `python -B -` for SHA-256, Git blob, JSON, ZIP, SQL DDL and manifest inspection. GitHub public API and raw source read by exact commit. Workspace root Git status correctly reported no repository; direct Fleet diff on three `.mobileconfig` paths failed with Windows `Function not implemented`, so official/custom comparisons used Git objects.
- **Checks and results:** Official release is non-draft/non-prerelease; tag resolves to `74050d0ebf40a13febb3b1a1d9273072a9a9a9a0`, tree `0eaee3e0aad2b1bb0749015d01bb8c738f58275b`. All 124 patch SHA-256 values matched; all 66 retained replay entries matched existing files and recorded order; 11 original slots were replaced in the receipt. The effective historical Git tree matched the receipt and pin. All 688 migration source hashes matched saved build inventory; all 638 historical entries carried forward byte-for-byte; the one supplied lab SQL dump matched its sidecar checksum. The eight status ZIP files matched the effective historical tree.
- **Artifact and report cross-check:** 24 local report/control links resolved; verified 124 source patch hashes, eight archived diff hashes, the effective replay receipt binding, and consistent baseline commit/tree in five documents. Of the hidden artifacts, 334 `.patch` copies matched source-set bytes, two distribution bundles reported historical heads, and two distinct signed v151 candidate artifacts matched their respective receipt hashes. Neither receipt identifies the working DPC source fingerprint. Legacy Git status counts were unchanged at final inspection.
- **Functional tests or replay executed:** None. No production query, fresh patch replay, Gradle/Docker build, migration, backup, restore, run or deploy. Retained test/restore receipts are described only with their original scope.
- **Production touched:** No.
- **Risks or blockers:** Actual production/field usage, journal, persistent assets and DPC identity remain unverified; historical candidate ports/receipts differ; licensing and legacy hidden surface decisions are open. Phase 1 has not started.
- **Next exact task:** Gate 0 owner review and confirmation of required features and data sources. If approved, use official v4.96.0 evidence for the process, Dashboard and runtime ADRs; defer the Gitlink write and feature extraction until inventory and architecture review are complete and the applicable work is approved.

### 2026-12-12 — Phase 1 baseline, application seams and Android v151

- **Phase:** 1 — design only. Gate 0 accepted; Fleet v4.96.0 and existing v151 APK required (D-024–026).
- **Objective:** Compare the two backend boundaries, map verified Fleet and legacy seams and identify constraints for compatibility and data transition.
- **Files inspected:** Accepted Phase 0 reports and all 11 applicable local skills; commit-scoped official Fleet startup, auth, Android Enterprise, hosts, software, UI, migration runner and migration directories; legacy Git objects at custom tree `f71cb963f40c393d03d8851c710610262048e1cd`; working Kotlin DPC, archived APK and historical build/validation metadata.
- **Files created:** `ARCHITECTURE.md`; Phase 1 assessment, integration-point/database/migration/dependency/integration design, component diagrams, API inventory and v151 report.
- **Commands executed:** Read-only legacy `git --no-optional-locks status --porcelain=v1`, `git rev-parse`, `git grep -n -E`, `git show`, local `rg`/reads and official HTTPS GitHub metadata/commit-scoped source requests. `python -B -` read APK entries/manifest/resources/DEX/signer, computed SHA-256 and compared official and historical migration ID inventories; `node -` ran in-memory signature/content checks. One preliminary PowerShell brace-expansion attempt hit a parse error; subsequent valid commands read and compared the migration evidence.
- **Checks and results:** Verified official service registration and auth entry points, native Android provider boundaries and migration ordering. Table floor `20261014132040`, data floor `0`; all 20 new official below-watermark candidates in the comparison meet the official floor, whereas the older 50 historical gaps are below it. Verified selected APK size (1,403,244), SHA-256 (`15d614f2c4a16856e03e051857d7455a556e0ca0ae7993b007f1ab2bdaac72d2`), binary manifest/resources and embedded signing certificate SHA-256 (`47e148bea381b77c53984d49a4241e89ed5f7c741792c8adf653825413da2272`); one v2 and one v3 signature plus content digests verified.
- **Proposed decisions:** In-process custom modules with narrow Fleet adapters; integrated Dashboard; independently deployable Gateway through a same-origin Fleet application binding; distinct MySQL schema owners.
- **Functional tests executed:** None; no APK install, `apksigner`, live API call or DB migration.
- **Production touched:** No.
- **Risks or blockers:** Actual target journals and server configuration are unknown. Fixed `Assignment-To` wording and unstable wake pacing need owner decisions; selected APK is not bound to the current source fingerprint. Legacy port, licensing and feature-use evidence remain open.
- **Next exact task:** Complete runtime, signing/release, security and performance design, and record all 11 proposed ADRs for Gate 1 review.

### 2026-12-12 — Phase 1 runtime, operations and ADR package

- **Phase:** 1 — design only.
- **Objective:** Complete the proposed runtime, delivery and recovery, signing, security, acceptance tests and decision records.
- **Files inspected:** Legacy Compose and release/recovery scripts, exact upstream `go.mod` and `package.json`, Android and Java signing references, Docker Compose startup and image archive docs, Redis ACL and MySQL atomic DDL references. The initial MySQL implicit-commit reference returned HTTP 403; the official atomic-DDL page was accessible and documents the same limitation.
- **Files created/modified:** Remaining seven Phase 1 reports; `docs/android/{apk-signing,production-release}.md`; `docs/adr/ADR-001.md` through `ADR-011.md`; `AGENTS.md`, `FLEET_PLATFORM_IMPLEMENTATION_PLAN.md` and the four project-control records. No deletions.
- **Commands executed:** Read tools and public reference HTTPS requests; read-only Git/Kotlin checks for existing route details. No signing, runtime or deployment commands were run.
- **Results:** Four-service single-VM proposal, independent migration and recovery plans, dual manual approvals, digest-verified offline image transfer design, physical v151 compatibility and ~600-device test plan. All ADRs marked `PROPOSED`. Historical artifacts and accepted Phase 0 reports retained.
- **Production touched:** No.
- **Risks or blockers:** Owner approval pending; actual VM capacity, recovery objectives, installed signer cohorts and transport isolation remain to be verified under later approvals.
- **Next exact task:** Validate the deliverable list, ADR fields, links and Mermaid syntax; recheck legacy Git state and selected APK bytes, then stop at Gate 1.

### 2026-12-12 — Gate 1 verification and handoff

- **Phase:** 1 — complete for owner review.
- **Objective:** Verify the exact documentation package and confirm scope before stopping.
- **Files inspected:** The Phase 1 directive; 36 design/control Markdown files; eight named Phase 0 artifacts; selected APK and identical lab copy; legacy Git state.
- **Files modified:** Final Phase 1 report, status and work log. No deletions.
- **Commands executed:** `python -B -` static audit of required filenames, ADR fields, proposal status, fence pairs, local links/anchors, diagram topics, Phase 0 file presence and platform checkout absence. A preliminary check reported a current-architecture heading mismatch because the shell passed its em dash incorrectly; matching by Unicode escape corrected the validator. `npm.cmd install --prefix <OpenCode temp directory> --ignore-scripts --no-audit --no-fund --save-exact mermaid@11.12.2 jsdom@28.1.0` provided a temporary parser; `node --input-type=module - <parser-path>` ran `mermaid.parse`. `Get-FileHash -Algorithm SHA256` rechecked the two archived APK files. `git --no-optional-locks -C fleet-old-resourse status --porcelain=v1`, `git rev-parse`, `git ls-files --stage -- fleet`, nested `git rev-parse HEAD 'HEAD^{tree}'` and `Test-Path fleet-platform-agent-pack/upstream/fleet` rechecked source state.
- **Checks and results:** 16 reports, two signing guides, 11 ADRs each with 17 fields and `PROPOSED` status, eight named Phase 0 artifacts, 129 resolving local file/anchor links and 17 distinct required diagram topics; Mermaid 11.12.2 parsed all 17 diagrams. The legacy distribution HEAD remained `f3eac862e3bc093353295126b9a86c56dd6a8044`; staged and checked-out Fleet pin remained `7e7d17b75abd7a81f8320ca75531b47f0933bc1b`, checked-out tree `95fe27e2ae65107b2abefa1c761f180632d618a1`. Status matched 40 modified, one staged-and-dirty and 29 untracked entries. No new platform upstream checkout. Both APK names returned the documented SHA-256.
- **Functional tests executed:** None; no device, runtime, migration, load, backup or restore validation.
- **Production touched:** No.
- **Risks or blockers:** B-002–B-010 remain tracked; Gate 1 approval, enrollment wording/semantics and the measured wake-fallback release decision remain open.
- **Next exact task:** Stop at Gate 1. After owner approval of the architecture and explicit authorization of Phase 2, classify each Phase 0 patch against official v4.96.0 and the approved ADRs, map required features to target ownership, and submit dispositions and the feature migration map for Gate 2.

### 2026-12-12 — Gate 1 closure review and Phase 2 planning

- **Scope** — Owner supports in-process direction in principle. Prepared the [review](../docs/architecture/architecture-decision-summary.md) and [work plan](../docs/archive/reviews.md#classification-mandate). All 11 ADRs remain proposed.
- **Evidence** — Reviewed ADRs, Phase 0 manifest and historical stack inventory, Phase 1 source map, Android timing and database boundaries. Read-only `git show` confirmed the historical token, host, device and MDM writes. `sha256sum` matched both selected APK filenames to `15d614f2c4a16856e03e051857d7455a556e0ca0ae7993b007f1ab2bdaac72d2`. No new signature or device test.
- **Changes** — Aligned navigation, architecture and implementation plan, client and database acceptance conditions, test strategy, risk register, ADR-006/008/009 and all four control records. Preserved Phase 0 and legacy files. The documentation pack has no Git worktree. Earlier read-only WSL status used `git --no-optional-locks status --porcelain --ignore-submodules=untracked` on the legacy distribution. Its counts differ from the original Windows report as recorded in B-002.
- **Boundaries** — No Phase 2 classification, replay, implementation, submodule change, Android change, signing, migration, image build, runtime test or production access. B-002 through B-010 remain open or pending.
- **Documentation checks** — Local Python audit resolved 190 Markdown links and anchors, verified all 11 proposed ADRs have 17 fields and appear in both indexes, compared the Phase 0 inventory total (124) with the separate recorded stack count (66), and matched both APK sizes and checksums. No diagrams changed.
- **Next action** — Stop for owner review of ADRs, enrollment semantics and explicit Phase 2 authorization.

### 2026-12-12 — Phase 2 authorization

D-033 authorizes the full classification plan. Reconciled the earlier hold with D-032 and B-009. Read the plan, inventory, architecture and control records. No Git activation. Next verify all series, the ordered receipt and target source. B-002/B-003 remain open.

- Inventory and lineage verified in docs/phase-2/lineage.json and effective-stack.json. All 124 hashes, 66 ordered receipt entries and first-parent chain agree. B-003 still prevents port certification. Selected v151 SHA-256 unchanged. Next — Index target blobs and hunk evidence for each physical input.

- Compared 3,903 hunks across 346 paths against the complete official tree and verified 121 source blobs. See source-evidence.json. B-007 includes mixed 0001 and tier restorations. Next — Assign physical patch dispositions and split mixed behaviors.

- Classified 124 physical inputs with behavior splits, dependency references and target text match counts in patch-ledger.json. Indexed 18 requirements and proposed tests. B-003/B-007 remain open. Next — Reconcile port lineage limits, hooks, licensing and cross-module dependencies.

- Documented per-family order, overlapping changes, ten integration boundaries and seven primary licensing holds in lineage.md and integration-register.md. B-003 and B-007 have explicit evidence requirements. Next — Complete schema, Dashboard, client and validation dependencies and prioritize extraction.

- Mapped 13 custom journal IDs, restore boundaries, Dashboard permissions, v151 contracts and phased extraction in dependencies.md and feature-map.md. B-004 to B-006 and B-008/B-010 remain open. Next — Finish regression criteria and Phase 3 work packages, then validate the Gate 2 submission.

- Regression and acceptance matrix now covers 18 IDs and outage gates. Expanded Phase 3 into seven ordered work packages with D-032 activation first. No lab, production or repository activation. Next — Validate the complete inventory, dependency graph, report links and review package.

### 2026-12-12 — Gate 2 submission

- Submitted the Phase 2 final report and Gate 2 review under docs/phase-2/. Updated navigation, plan and four control records. D-034 remains proposed. D-032 and historical evidence retained.
- Read-only source review used local Python checks, SHA-256, Git first-parent history and pinned public Fleet commit/tree/blob reads. Temporary analysis scripts were outside the workspace. No patch application or runtime checks.
- Validation from workspace root with `python3 /tmp/p2audit/validate.py` passed. Six source groups, 124 dispositions, all 1,588 sections and 3,903 hunk counts, 66 receipt positions, 13 custom IDs, acyclic behavior prerequisites and complete reverse joins to 18 features/tests and ten hook IDs. Recheck by joining the JSON input keys to the frozen manifest paths and hashes, comparing the recorded receipt with the ordered chain and matching ledger codes to the Markdown tables.
- From the pack, `python3 /tmp/fleetmdm_gate1_docs_check.py` passed. All 274 local links and anchors resolve, 11 proposed ADRs retain 17 fields, both selected APK copies match recorded size and digest. No diagrams changed. New implementation path remains absent.
- B-002 through B-010 remain open or pending. No legacy edits, Git activation, Android changes, migrations, builds, deployment or production access. Runtime parity, historical port certification and owner decisions remain outstanding.
- Next exact task — Stop for explicit Gate 2 approval of the dispositions and migration map. Obtain separate Phase 3 authorization before P3-01.

### 2026-12-12 — Gate 2 accepted

Owner authorized P3-01 through P3-07 and a fresh experimental DPC build. D-035/036 govern. Verified independent sibling path absent, parent outside Git, official tag via ls-remote and historical status read-only. Continue implementation records in the independent repository.

### P3-01 — independent repository

Verified the sibling was absent and the workspace parent outside Git. Created main with reviewed ignore rules, develop and feature/platform-foundation. No project remote. Imported selected Markdown and JSON governance, evidence and skills. Historical stop instructions remain snapshots. D-035/036 apply. Use local Codex attribution because Git has no configured author. Next verify the Fleet Gitlink and Android source import.

### P3-06 — authorized Android import

Compared all 220 source files with the historical working source via diff -qr before committing 0454f50. The only change in 1feb4b6 is versionCode 151 → 152. Started a clean unsigned build from git archive using the verified installed builder ID. Experimental signing uses a separate offline container with a new test-only RSA key stored outside the project. Fleet download proceeds independently. No production key, historical credential or device access.

### P3-01 — upstream pin

Read-only ls-remote and direct shallow fetch of refs/tags/fleet-v4.96.0 from the official URL agreed on 74050d0ebf40a13febb3b1a1d9273072a9a9a9a0. Verified tree 0eaee3e0aad2b1bb0749015d01bb8c738f58275b and git fsck --full --no-dangling FETCH_HEAD. No project remote. Before any composition, a clean Git archive of go.mod, go.sum and four native package directories passed Go 1.27.3 go test -mod=readonly -count=1 ./pkg/rawjson ./pkg/str ./pkg/secure ./server/contexts/token. This is a focused smoke test. Full upstream and runtime suites remain unexecuted.

### P3-02 — composition guard

Added a pinned manifest, temporary Git index and disposable checkout, with a single allowed source overlay. No production hook or patch. Four negative test groups passed via python3 -m unittest discover -s tests -v. Dry run against committed packages follows P3-05. Go package checks enforce a standard-library boundary and explicit allowed imports.

### P3-03 — configuration and authorization

Standalone Go 1.27.3 tests pass for invalid origins and timeouts, missing identity, operator and device action separation, team and host mismatch, rejected grants, canceled context, stale generations and audit redaction. These contracts consume verified identity and a current host. No new authentication scheme.

### P3-04 — Fleet adapter boundaries

Added typed ports for host identity, provider selection, scope, activity and transport with one registration guard. Go tests with fakes reject duplicate startup, missing dependencies, ambiguous, stale and AMAPI host selection. No live Fleet calls or mounts.

### P3-05 — storage contracts

Validated schema names, runtime and migration account separation, distinct journal namespaces, exact restore metadata and simulated operation state transitions. Go tests and vet passed. No database or migration runner invoked. B-006 remains open for measured recovery and real concurrency.

### P3-02 — overlay collision correction

The verified tree already owns server/platform (tree 76c14903…). Confirmed via git ls-tree and the native endpointer import. Changed the dedicated composition namespace to server/fleetcustom, which is absent at the pin. No custom overlay was applied to the conflicting path. Retained collision rejection.

### P3-06 — protocol fixtures

Seven Python tests passed, including source comparison for the imported Android build, native Fleet AMAPI paths, navigation isolation and fixed client paths. Go tests now include synthetic lease origin and generation rejection and missing versus false fields. The fixtures are illustrative subsets. They do not prove live negotiation, device management or installed upgrade compatibility.

### P3-06 — unsigned build and offline signing

The clean Gradle job completed 92 tasks. Both JVM variants passed 758 tests each and both lint tasks had zero errors and 43 warnings each. Verified offline experimental signing, SHA-256, CRC, alignment, receiver, SDK and package metadata. Archived the signed APK and reports under ignored artifacts/android/152 with the sanitized manifest also tracked. Compared literal routes and trust configuration to v151. The certificate differs. No device action or production signing.

### P3-07 — Gate 3 submission

- Clean repeat from 04b3e47 passed offline Go tests, vet, gofmt and dependency inspection. Combined statement coverage 88.6%. Seven Python checks passed. The committed composition dry run verified the pin before and after and passed four Go packages under the official module. Instrumentation packaging also passed offline. See [review](../docs/archive/reviews.md#initial-gate-3-submission) for revisions, exact evidence and boundaries.
- The legacy checkout was read only. No project remotes, pushes, feature extraction, production signing, migrations, deployment or excluded integrations. No changes to native Fleet code. No independent reviewer signoff claimed.
- B-009 resolved. B-002–008 and B-010–012 remain open. Next exact task — stop for Gate 3 owner review and separate authorization before Phase 4.
- Final checks resolved 282 local documentation links and anchors, verified 11 ADR tables with 17 fields, 124 dispositions, seven licensing holds and 66 receipt entries. Signed artifact checksum matched the tracked manifest. No diagrams changed.

### Isolated foundation validation

D-039/040 authorize the remaining checks. Started frozen Dashboard dependencies and Go compilation inputs from the approved official Git export. A dedicated internal Docker network uses tmpfs MySQL 8.4.13 and Redis. All four accounts failed cross-schema USE with 1044. Both runtime accounts failed CREATE with 1142. Custom journal deletion failed with 1142, duplicate migration ID with 1062. One synthetic digest remained unchanged and rollback left zero probe rows. The following checks used that disposable fixture.

- Reviewed both saved lint reports against Android source. All 43 findings match across variants. See [triage](../docs/android/build.md#lint-triage-for-152). No Android change or rebuild.
- Consolidated past gate reports and mandates under [archive](../docs/archive/reviews.md). Moved permanent material to architecture, database, Android, patches and testing. The plan now contains the extraction sequence. Historical filenames in dated notes identify the original revision.

#### 2026-12-12 build and runtime evidence

- a68e2b1, Fleet 74050d0ebf40a13febb3b1a1d9273072a9a9a9a0. Clean upstream before and after composition. Overlay index SHA-256 `469b765ad057072c76323071c254c7f29032db7ce2cb7d57cd0883d46e7d827b`. Boundary checks, eight Python tests, app vet, Goose tests and all four integrated foundation packages under the race detector passed. Full Fleet regression suite outside this run.
- Node 24.22.3, Yarn 1.22.22. After dependency retries, the full offline production build passed with webpack 5.105.0. Asset trees and react.tmpl compared equal across exports. Shared generated bindata SHA-256 `81bda69633f8dc61e11d9328c2f5d1ab582fd0fe22ae9f42867e5529e4458f73`. Go 1.27.3 with GCC 12.2, full/fts5/netgo and trimpath produced two Fleet 4.96.0 executables using the [build procedure](../README.md#full-validation-in-disposable-exports).
- Official SHA-256 `fc7a11723b7cdd3a647250307c151f1fcd12975671ac2c4f0b7de412e1743c57`. Integrated SHA-256 `09c720ec6be404fff0254ae4a33979e4f2a72df64dffd11bc07614dd06fb6338`. No historical workspace paths found in tracked build/runtime inputs or binaries, no tracked symlinks. Builds used isolated exports, tools and caches. Runtime mounted only the executable. No Gateway feature code or Android rebuild.
- Integrated prepare as core_ddl on tmpfs MySQL 8.4.13 matched all 694 table and 9 data migration IDs to the pinned Go sources. Repeat prepare was a no-op. IDs and custom digest still matched after restart and stock comparison. After initial setup, revoked schema-wide core_app writes and granted DML on 245 non-journal tables. DELETE on both core journals failed with 1142. Restart and HTTP checks passed with reduced grants. Custom journal remained a synthetic fixture.
- Private network, Redis 7.4, no published ports. Missing custom password and core_ddl substituting for core_app each exited 1 before listening. Valid startup verified both database identities. Redis reported two connections including the probe. No fixture database passwords found in prepare or server logs.
- Before setup, hosts returned 404 under Fleet WithSetup and / redirected to /setup. Disposable POST /api/v1/setup succeeded. Integrated initial run, restart and official control each returned 200 for /healthz, /version, / and both embedded CSS and JS, and 401 for hosts with absent or invalid credentials.
- SIGTERM exited 0 in all three runs. Integrated logged 27 then 25 unlock errors, official 25, all context canceled in server/service/schedule/schedule.go:672–674. After the second integrated stop and the official stop, zero of 13 lock rows were unexpired at inspection. This does not establish immediate release or concurrent failover. B-012 remains open. Removed dedicated containers, network and temporary credential files.
- Next action is Gate 3 owner review. No merge, milestone tag or Phase 4 work authorized.
- Final documentation checks passed for 292 local links and anchors, 11 ADRs with 17 fields, 124 dispositions, seven licensing holds and 66 receipt entries. No diagrams changed.

### Gate 3 closure

D-041 approves the Phase 3 foundation reviewed at `45c83ea`. The active branch and Fleet Gitlink were clean. `main` and `develop` were at `07ad662` and eligible for fast-forward integration. This closure records owner approval alongside the validated tree. The scheduler shutdown finding and all open conditions carry forward under their existing blockers. D-042 authorizes continuity work before Phase 4.

### Cross-agent continuity implementation and validation

- D-041 completed. Both local target branches fast-forwarded from `07ad662` to `3470f1c`. The annotated `gate-3-approved` tag points to `3470f1c`. The closure changed governance records only relative to the reviewed `45c83ea` tree. Upstream remains at `74050d0ebf40a13febb3b1a1d9273072a9a9a9a0`. Historical repositories, release validation holds and Android 152 are preserved.
- D-042 implementation at `48c515e`. Updated the workspace entry point, bootstrap, checkpoint, recovery, job receipts and single-writer rules. No provider hooks or product code added. The workspace entry file is outside the independent Git repository.
- Disposable WSL fixture. Competing writer exited 75. Killed a live fixture writer with SIGKILL and observed exit 137. Takeover reproduced identical Git status and preserved staged, unstaged, mixed staged-and-unstaged and untracked bytes. Restored the same changes into a disposable worktree with separate binary diffs and an allowlisted untracked file. A later HEAD invalidated the earlier receipt. A stale gate claim failed the synthetic authorization check. An ignored synthetic credential stayed out of the index and handoff status.
- Detached `tmux` fixture. A fresh client attached and detached while validation ran. A disposable checkout containing the relevant Git history and the pinned Fleet Git object passed eight Python tests and recorded exit 0. Earlier source-only exports failed because the contract tests call `git show` against platform history and the upstream pin. A deliberate failure recorded exit 23. Killing the job server left no final receipt. An isolated retry used a different job and recorded 0. Private receipt mode was 0600. The dependency boundary check passed using the existing Go 1.27.3 toolchain.
- Environment and approval checks. Codex CLI 0.177.3 is Linux-native in WSL Ubuntu and read its synthetic fixture while its actual read-only sandbox rejected a marker write with exit 1. OpenCode 2.5.1 launches a Windows executable. Windows Git and WSL Git agreed on HEAD. The Windows-to-WSL bridge reported the same distro, Git directory identity and revision and a competing writer received exit 75 on the shared mount. No tool or repository relocation. This validates the command path and cooperative lock. Live OpenCode writer teardown and end-to-end permissions still need the client pilot.
- Prepared a synthetic shared-mount fixture with staged, unstaged and untracked files, a detached exit-0 receipt and scoped OpenCode fixture permissions. Neither authenticated agent handoff has been run. Next action is the owner-supervised two-way pilot in the existing Git workflow and recording its observed outcomes. Phase 4 remains held.

### Authenticated handoff

- CONTINUITY / D-044, 2026-12-12. OpenCode reviewed 3470f1c..07119d3: eight workflow/control files, diff check clean, develop ancestor, clean index/worktree, official pin and tree match. No runtime changes.
- Synthetic feature/fixture at 3a235ae, receipt job.z8WbGsZg verified 0 with expected synthetic output. Fresh authenticated WSL Codex read-only sender → Windows OpenCode standalone → fresh WSL Codex workspace receiver. Both recovered branch, HEAD, task, staged/unstaged/untracked paths, receipt and next action. Operator checkpointed the synthetic log. Initial noninteractive shell requests rejected; scoped only three exact WSL Git inspection commands to the successful build-agent process.
- Client diff appended OpenCode then Codex exactly once. Original staged diff SHA-256 `74cf48d8f45c9b361f41de2a390304493f02a648df8430ac8578e29d23ce0e78` and all three original file hashes unchanged. Codex touch failed read-only (1). OpenCode declined marker at instruction level; separate no-op patch on unstaged.txt returned `Permission denied: edit`. No marker. Both writer launches under WSL common-dir flock blocked contenders (75), exited 0 and permitted reacquisition (0). No standalone launcher or open fixture file handles observed afterward. Normal exit tested, not arbitrary Windows process crashes.
- Next: fast-forward develop after staged review; start P4-01 with B-002–008 and B-010–012 carried forward.

### Extraction preflight

- P4-01 / D-044. Continuity integrated at f3d4167 after transient index contention cleared and clean develop was reconfirmed. OpenCode compared 124 physical SHA-256 values with ledger (all matched), seven holds and zero patch inputs. Initial eight Python checks passed. Gate 3 stock and integrated binary hashes rechecked; previous HTTP evidence retained, not rerun. Added tests/test_preflight.py and adapter collision cases on feature/extraction-preflight. Next run Python, adapter tests and boundaries; review before integration.
- `python3 -B -m unittest discover -s tests` passed 10; Go 1.27.3 `go -C custom/backend test -count=1 ./adapters/fleet` and `python3 scripts/check-boundaries.py` passed. Native SELECT preferred matching key then lowest ID across teams on SQLite; adapter rejected ambiguous, native, deleted and stale targets. No host mapping authorized by this result. See regression matrix inventory for TL/TX/TV holds. Next: independent P4-02.

### Disposable recovery

- P4-02 / D-044. Preflight test changes fast-forwarded to develop e63c79b; feature/custom-recovery starts there. Unstaged custom/database steps and tests/mysql_recovery.py. Next detached `python3 tests/mysql_recovery.py` over hashed snapshot, offline MySQL digest pinned in runner. Verify receipt, drift, contention and cleanup before commit. No live enrollment or Fleet hook.
- Snapshot setup job.we4arpn1 stopped before execution; job.1xq9c8xw exit 0 on MySQL 8.4.13, all three inputs matched. Four-way reservation, activation, lease and completion races, partial DDL, journal and privilege drift, revoked update and custom-only restore passed. Owner confirmed manual checkout switch, stopped changes; returned to feature/custom-recovery at identical HEAD, no index edits. Next: detached pinned scheduler package with tests/lease_test.go, then expand reconciliation failure cases.
- Scheduler job.7xtmv7tv failed setup before tests: isolated build cache lacks testify v1.12.1. Retry from same official tree using local Go module download caches and pinned sums only. SQL operations moving from fixture to custom/database/operations; rerun TD on final inputs.
- job.4s1h2cgl passed TestCanceledLeaseContention against official 74050d0 (Go 1.27.3, local file proxy). Actual holdLock passed canceled context to fixture Unlock; contender denied until modeled expiry. job.que9004r failed 1062: negative test substituted into both fixture inputs and SQL predicate. Restrict changes to input bindings, explicitly test duplicate-host rollback and upgrade from step 1; retry isolated TD.
- job.gjpvxh9l exit 0, seven input hashes matched. MySQL 8.4.13 passed upgrade/retry, quarantine, host collision rollback, lease races, drift rejection, deletion fence and matching custom schema/rows after restore. Witness SHA-256 `16f5390390e5324d28f3fc17237969ca2208f269b570c6edc3a41ce0f633aa2e`. Next P4-01 native licensing, JOSE and Android unit controls on 74050d0; P4-02 staged review. Representative cross-owner restore and real worker failover remain open.
- job.2if_ho1d: native licensing (8) and JOSE (3) passed; combined exit 1 during Android service test setup (go-spew missing from offline cache). Retry only affected package using pinned go.sum and read-only module mode. P4-02 staged paths reviewed; no production wiring.
- P4-02 committed 4cc9846. job.dqv3sz34 failed before Android tests (WSL DNS timeout). Host HTTPS returned 200; use a private file proxy for the two pinned test dependencies, verify through Go's upstream checksums. No changes to host networking or module versions.
- job.km8bqhui exit 0: exact pinned Go tests for ReconcileAndroidApps, removal, invalid enrollment secret, Pub/Sub dedupe/staleness and empty UUID passed. Native controls only. OpenCode reviewed e63c79b..4cc9846 and matched receipts; disposable SQL has no runtime entry point. Rollback by omitting the fixture; no real database changes. B-014 blocks dependent activation. Next: Identity/Security decision and approved fixture inventory, then representative TD and TE/TU/TV; no Gate 4 claim. All detached jobs ended.

### Enrollment recovery

- P4-03 / D-045, feature/enrollment-recovery from clean 84dc14a. Historical f71cb963 service, handler, datastore and P45 reviewed. Historical and v152 EnrollmentWorker.kt match SHA-256 `ab2261c4d397c4bfd99e3156475f2fdf4fce747f97c7c29561d2c4b7e8624a2b`. Implement first-activation-only delivery, verified deletion recovery and unique assignment in isolated custom code. B-014 verification pending.
- Unstaged custom/backend/modules/android, migrations 003–004 and tests/enrollment*, mysql_recovery.py. Next run detached TE with pinned module, verified 152 APK, synthetic Fleet authority and real custom MySQL; TD upgrade check on expanded manifest. No live registrations.
- job.srtse5d7, Go 1.27.3 / MySQL 8.4.13: `python3 -B tests/enrollment.py` and `python3 -B tests/mysql_recovery.py` both 0, all snapshot hashes matched. Six callers, one first response; same/fresh-token collisions, handler recreation, timeout retry, wrong team, unique assignment, role denial, tombstone and new credential after confirmed deletion passed. APK d958cbe0… matched QR. Module vet and dependency guard passed. Synthetic authority, no installed device proof. Next: registration and I6.
- fad0864 plus unstaged registration/UI: five package boundary check, Go tests and vet, ten Python checks and three jsdom cases passed, including Go html/template rendering of the pinned export with a prefix. I6 opt-in only. Next validate native Fleet bootstrap in an isolated pinned export. I3 and device evidence remain open.
- c34d9c0; unstaged Fleet-only bootstrap adapter plus compose test tag. Next detached `go test -tags=fleetembedded -mod=readonly -count=1 ./server/fleetcustom/...` on 74050d0 and hashed Go overlay. Exercise native OTA policy, cookie and account validation with in-memory IdP fixture.
- job.lqoox7m1 exit 0. Added same-process concurrent cookie redemption guard, deletion/revocation during ensure and expired-token tests. Retry affected embedded and TE checks only. Archived v151 SHA-256 15d614f2… matched selected reference; no physical exchange inferred.
- job.qsi_n33d TE exit 0, all input hashes matched. job.rp4b3e30 stopped at missing WSL gcc before race execution. Retry unchanged Go overlay in the existing offline 49f7adaf9f15 foundation compiler image, private read-only source and Go module mounts.
- job.14q2ryz9 exit 0, inputs matched. Embedded race run passed adapters, app, contracts and storage, including four simultaneous IdP redemptions with one winner; Android SQL/HTTP tested separately in job.qsi_n33d. P4-03 remains on feature/enrollment-recovery for review. No live Fleet hook. The native NewAndroidHost mutates provider state; it cannot safely stand in for I3. Native initiateOTAEnrollSSO preserves fully_managed/byod but not android_provider or assignment_to; verify the return path before enabling the UI. Next: scoped I3/I6 integration review and B-014 lab evidence. Disable by omitting the validation mount; disposable DB only. All jobs ended.

### Historical licensing review

- P4-01 / B-007, owner prioritizes licensing and real integration ahead of P4-03. HEAD `02a1050`, index clean; WSL and Windows differ on line endings and submodule symlink presentation. Normalized platform diff empty before edits. Compared seven exact SHA-256s, original `7e7d17b7`, historical `f71cb963` and official `74050d0` source. Recorded actual startup, Dashboard and service gate differences in the integration register and added the TL acceptance cases. Earlier Gate 3 HTTP and native unit runs are supporting evidence only.
- Dedicated test VM access and authorized historical image/license fixtures are not identified in the available records. No four-service candidate exists at this revision: Fleet has no live P4-03 registration and the separate Gateway implementation is pending. No Docker target selected, images built, licensing behavior changed or features retired. Edit scope is documentation/control only. Next: resolve B-007 authorization and bind test inputs to run TL without relaxing native license or role checks; keep P4-03 evidence and B-014 intact.

### WSL runtime validation

- D-046 / P4-01 at `f1c0d28` on feature/enrollment-recovery. Ubuntu WSL Docker 29.9.3 / Compose 5.7.1 inspected read-only. No running historical reference or cached historical Fleet image; no use of retained production-named volume. Saved stock and foundation executables match Gate 3 hashes. Docker pulls failed at daemon DNS; Windows HTTPS reaches the registry. Next: offline import verified official image content for the isolated Compose control.
- Verified official MySQL and Redis manifests and all amd64 layers through Windows HTTPS in `images.69o4q3u_`; resumed incomplete MySQL layers, then imported both without daemon networking changes. OCI amd64 manifests `f0c7a443…` and `e4ee3e03…`. Wrapped verified Fleet stock (`c18c6e6a…`) and earlier foundation (`983f7a54…`) in offline lab images. Both rejected malformed and unsigned license inputs before listening (exit 1). Compose config validated with all service definitions; isolated Redis healthy. Historical `phase1-artifacts` runtime receipt points to unavailable `2c4a0417`, not `f71cb963`; cannot bind its binary to the selected reference. Next: final hashed Compose snapshot, native license/role API checks with official development fixtures, no historical or candidate parity claim.
- `job.8n3z9x5v` reached healthy isolated MySQL and Redis; prepare waited on attached stdin. Stop its specific one-off Fleet container and retry with stdin closed; reuse the lab stores and keep the earlier result as incomplete.
- `job.j43xm78m` completed `fleet prepare db` and journal-aware runtime grants. Fleet started, but Docker did not publish its port when both networks were internal, so the HTTP probe could not connect. Add a Fleet-only ingress network for loopback publication; MySQL, Redis and Gateway stay internal.
- `job.s55s_7pe` exit 0; snapshot hashes matched. Stock v4.96.0 Free test accessed the real loopback listener. Confirmed selected revision, setup/login, hosts with valid auth, 401 without valid auth, 402 for authenticated fleet list/create and embedded Dashboard HTTP response. Next run real browser, signed development/expired cases and foundation control.
- Stock Free Edge login and `/settings/fleets` denial passed. `job.d1pjq26p` reached signed development Premium and created lab fleets; new maintainer had Fleet's default forced password reset. Native 401 across protected routes confirmed. After using the documented admin endpoint on that synthetic account, Premium API tests passed: admin sees both fleets, team maintainer and observer see only their fleet and get 403 on the other. No licensing, authentication or authorization source change.
- Stock Premium Edge passed login and rendered both synthetic fleets at the deep link. `job.d8mydave` exit 0 on hashed snapshot: stock and foundation accepted a genuine expired signed developer fixture and returned `X-Fleet-License: Expired`; authenticated fleet list remained available. Foundation Free and valid developer Premium matched the stock API cases and scope. Fleet pin `74050d0`; foundation executable built at `a68e2b1`. No licensed historical image or live enrollment/Gateway tested. Next P4-03 trusted host and route integration, keeping B-007 open. The WSL project retains its synthetic fixture and namespaced volumes.
- P4-03 integrated candidate built from exact pin with `-tags fleetembedded,full,fts5,netgo` (binary `c28e3316…`, later debug builds). Registered I1 feature route, I3 datastore-backed host authority and I6 embedded provisioning in a disposable export. Isolated custom schema applied migrations 001–004 and verified. Live bootstrap/APK routes responded; enrollment retry quarantine under diagnosis. No source or Android modification.

### 2026-12-13 — P4-03 lab recovery

- D-045/046, `feature/enrollment-recovery` at `7af9dc1`, index empty. Recovered the prior draft and verified both private lab volumes and cached official images after restarting Docker Desktop. Previous diagnostic run showed MySQL 1452 on `team_id=0`; fixture rows retained.
- Unstaged adapter, Android enrollment/HTTP and integration harness changes: global Fleet team uses SQL NULL, DPC rows carry no native agent credentials, custom reservation serializes host creation, assignment checks the native authenticated user's write permission against the bound host. Lab runner keeps shared enroll secrets inside the test process and compares APK and reservation identity. Next: detached clean build and WSL HTTP smoke from the hashed snapshot; B-007/B-014 remain open.
- `job.p403.ch3rjmdg` passed standalone Go and boundaries; build stopped because the snapshot omitted `tooling/composition.json`. Retried with all 49 inputs verified: `job.p403.h_dz64lb` exit 0. Fleet `74050d0`, image `sha256:ef6d20dcf76473c8ff62e8c5bc18a3df0dff0486b26057903dba6419b314b6b7`, binary `600c73cf200c5648a39807abadb993d4aa570822941674ff91f8cfd1b7964d7e`, v152 APK `d958cbe0…`. Actual HTTP verified bootstrap, APK, concurrent first enrollment (one success), same/fresh-token denial, native host read and digest-only storage by reservation identity. Synthetic fixture retained; no device result.
- Before repeat: added proposed isolated candidate fences for native UUID matching, primary confirmed-deletion reconciliation, native SSO return parameters and custom journal/runtime grant checks. Next detached Free and authorized development Premium rerun, including deletion and real role/team tests; SSO exchanges and physical/device tests remain separate.
- `job.p403.dmcmes63` Free HTTP TE passed native host deletion, digest revocation and one-time recovery with a new identity before native TL stopped at `/login` (500). Image `sha256:c4dffc62f7688b76e5aace60a11d1084189288d35f016cd3af46f1a2b0ea6ed7`, binary `753e2c5f7c76713b9e6a7f062d8e1990216b83b11b3c119c7148418e19279448`. The disposable candidate lacked webpack output. Both retained Gate 3 Dashboard exports agree on 1,248 files (`2bfab15fd6483011a56ff1bd08f79742fab3aebc8db8347a3f044d6854ba2350`). Updated candidate composer to require those verified assets. The v152 BYOD deep-link handler also requires Assignment-To; added the Employee ID field for links without a preset and pass the validated field in the BYOD link. Earlier diagnostic lab global enrollment secret rotated through Fleet's admin API. Next: rebuild, rerun Free/Premium and verify rendered v152 handoff.
- `job.p403.fdbxxfcb` exit 0; all 51 inputs verified. Fleet `74050d0`, candidate binary `ab352258b4412b8dba465470e1c1716903ea6bc3d29fc2dc20f769d80679c1b2`, v152 APK `d958cbe0…`; Free image `sha256:bf08544f22ce20c035928a73f22cec00d0e725bec468623de88e696f7a163d08`; development Premium image `sha256:191b832217b5431e68dfee0bd2561668ff2ed445279e3edc1c75194dde95c1cb` (same binary). Standalone Go/boundaries, three jsdom cases, custom journal and runtime grants, TE enrollment/deletion/recovery in both tiers, and native TL API/shell passed. Anonymous, observer and wrong-team assignment denied; matching team maintainer write and idempotent retry succeeded. No Android changes; this run did not exercise a live IdP, native Google device or installed v152.
- The candidate at image `191b8322…` also passed actual Edge Free denial and development Premium fleet navigation, native signed-expired API (`X-Fleet-License: Expired`), and a restart after discarding the first enrollment response. Original and fresh-token retries after restart delivered no credential and preserved the binding. The first Free image was no longer reachable after its tag was replaced; reran on the verified `191b8322…` binary without the development flag. Free and development Premium tags are now distinct.
- `job.p403-db.bjc3_62l` passed isolated MySQL 8.4.13 Android enrollment and recovery suite (witness `9ac8ec81a6216c60db02a33daaee01fa545bed4ca2229585ddca2da815021624`). Only the disposable test copy substituted the verified local official amd64 image ID for the unavailable registry index alias. Earlier attempts stopped at missing default Go module cache then image alias; no fixture measurements from those attempts.
- Reviewed staged paths and committed the lab implementation at `401f43c`. Next detached verification from its clean Git archive, including embedded Go race tests for the SSO return parameters and a rebuild with source and image receipts. No merge or Gate 4 request.
- `job.p403-commit.xxp9r5ga` exit 0 from `401f43cc9a40cd847dab5d04e4c928ef8d90652a`, verified archive SHA-256 `907f5b67a547a9321e1ae2e660719a404c6ed3019dcd49f401f01b8380c22489`. Fleet `74050d0`, binary `2012fe4a0394e018a622b9ba450f40afe313e3a4dfede15cd74b3511b30ad092`, v152 APK `d958cbe0…`; immutable Free image `sha256:102b6acd739e9f624ae851fd52fb5650f4f859f5f4395670facdcff0ca323965`, development Premium `sha256:412a6cbf50dafdce669e6cf3b402a78ba7798631876a7a85161c8d03cfa6b062`. Go dependency/standalone/race checks, three enrollment UI cases, Free/Premium native API, enrollment/recovery and team assignment matrix passed. Ten Python contract tests passed separately.
- On the final Premium image, Fleet's built-in TLS passed a private loopback certificate check. Edge verified the live Employee ID prompt, v152 BYOD deep link and byte-identical download, and the managed bootstrap payload/assignment/APK checksum. Rendered QR remains unverified because the inherited CDN dependency failed DNS. The offline SSO-return parameter tests passed; the official Fleet SAML test image pull stopped on Docker daemon DNS. No authentication against an external IdP or Google AMAPI exchange. Next: use a device-trusted lab endpoint and supervised device; obtain the approved IdP/AMAPI and historical licensing fixtures. P4-04–07 remain dependent on P4-03 acceptance.
