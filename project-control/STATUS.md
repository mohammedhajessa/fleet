# Project Status

**Current phase:** Phase 4 — Incremental Feature Extraction
**Overall status:** D-044 authorized after B-013 passed; Gate 3 conditions retained.
**Production touched:** No  
**Current approved task:** P4-03 enrollment integration after native licensing controls in Ubuntu WSL (D-046). Historical entitlement comparison remains open under B-007; B-014 remains open.
**Mandatory initial release:** Official Fleet v4.96.0 (`fleet-v4.96.0`), commit `74050d0ebf40a13febb3b1a1d9273072a9a9a9a0`, tree `0eaee3e0aad2b1bb0749015d01bb8c738f58275b`. Provenance and independent Gitlink verified.

## Completed
- [x] Repository and Git state inspected; legacy committed, staged and checked-out Fleet revisions distinguished
- [x] Official v4.96.0 tag, commit and tree verified; historical v4.94.1 preserved as evidence
- [x] 124 patch files and exact hashes inventoried; 66-entry legacy replay receipt checked
- [x] Custom backend, Dashboard, Remote Gateway and Android DPC inventoried
- [x] Docker Compose, image, database and migration inventory documented from source and available records
- [x] Update/backup/restore/rollback scripts and historical validation inventoried
- [x] Feature/dependency map and candidate Fleet integration points documented, with initial v4.96.0 upstream overlap analysis
- [x] Licensing changes separately identified; no authorization inferred
- [ ] Current production topology, image digests, features in use, live journal, backup/restore and installed APK identity confirmed by the owner
- [x] Gate 0 approved by owner
- [x] Compared backend options against official v4.96.0 and documented proposed architecture, DB/Gateway/Dashboard, migrations, runtime and recovery
- [x] Read selected v151 binary metadata, checked SHA-256, verified APK v2/v3 signatures and documented client contract/production signing plan
- [x] Wrote 16 Phase 1 reports, 11 proposed ADRs and two Android signing/release guides
- [x] Validated 17 Mermaid diagrams, ADR fields, 129 local links and legacy Git status
- [x] Rechecked selected v151 SHA-256 and documented outage validation and database recovery conditions
- [x] Prepared [Gate 1 review](../docs/architecture/architecture-decision-summary.md) and [Phase 2 work plan](../docs/archive/reviews.md#classification-mandate) without starting classification
- [x] Owner authorized Phase 2 under the existing architecture and exclusions
- [x] Reconciled six manifests and 66 ordered receipt entries. Classified all 124 physical inputs against official v4.96.0.
- [x] Prepared [Phase 2 report](../docs/archive/reviews.md#classification-results), [Gate 2 review](../docs/archive/reviews.md#gate-2-submission) and [Phase 3 plan](../docs/archive/reviews.md#foundation-mandate).
- [x] Gate 2 approval and explicit Phase 3 authorization received

- [x] Verified immutable pin, isolated composition, contracts, schema boundaries and regression fixtures.
- [x] Built and verified experimental DPC 152. See the [Gate 3 submission](../docs/archive/reviews.md#initial-gate-3-submission).
- [x] Built both full Fleet variants and Dashboard. Verified disposable database boundaries, restart, HTTP authorization and shutdown. Reviewed all 43 lint warnings.
- [x] Gate 3 approved with all open conditions. `develop` and `main` fast-forwarded to `3470f1c` and annotated `gate-3-approved`.
- [x] Baseline checkpoint, recovery, and detached-job protocol implemented. Disposable WSL checks passed.
- [x] Authenticated Codex ↔ OpenCode pilot passed under D-044.

Reports: [Phase 0 index](../docs/archive/current-state.md), [official baseline](../docs/archive/official-baseline.md), [Phase 1 final report](../docs/archive/reviews.md#architecture-review), and [ADR summary](../docs/architecture/architecture-decision-summary.md).

## Current blockers
See [BLOCKERS.md](BLOCKERS.md) and the [risk register](../docs/architecture/architecture-risk-register.md) for current evidence gaps, owner decisions and future acceptance conditions.

## Next exact action
Use the isolated WSL Compose project for P4-03. Verify the Fleet-owned host seam, actual route registration, SSO return and device parity before activation. Complete the historical and current-candidate [TL comparison](../docs/testing/regression-matrix.md#tl-integration-comparison) when reference provenance and candidate services are available.

## Last updated
2026-12-12
