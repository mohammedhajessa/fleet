# Phase 2 work plan — patch and feature classification

**Authorized under D-033.** See the [Phase 2 report](phase-2/phase-2-final-report.md) for completed analysis. Limit the work to read-only comparisons and review records. Do not initialize a checkout, alter a Gitlink, apply or retire patches, write application code, run migrations, change Android, build images or contact production. Keep the Gate 1 exclusions in force.

## 1. Establish the review population

The maintainer will use the [inventory](phase-0/patch-inventory.md) and [hash manifest](phase-0/patch-manifest.json) to reconcile paths, sizes, digests and manifest order. Preserve a row per physical input, even for identical content. Record missing, unlisted or changed bytes as discrepancies and block affected conclusions. Preserve Phase 0 unchanged.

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

## 2. Reconstruct lineage from records

1. Build a per-version ordered index keyed by base commit, stack, position and input path plus SHA-256. Link each replacement to its original slot, preimage and prior digest. Link follow-ups to the specific prefix they require. Distinguish reuse, replacement, additive changes, duplicates and supersession. Flag cycles, gaps and uncertain parentage.
2. Compare the v4.94.1 receipt identified by `effective_baseline_evidence.order_source` against `effective_stack.entries`, `replayed`, stack hash and recorded result tree. Expect 51 positions with replacements at 1, 4, 26, 34, 35, 38, 39, 44, 45, 50 and 51, then six follow-ups and nine additives. Retain the replaced originals as separate evidence.
3. For v4.95.0 and v4.96.0, trace each series independently. For v4.96.0 check the additional replacements at 52–59, account for slot 60 separately and reconcile the Dashboard follow-up. Investigate missing parent/prefix bindings, eight versus nine follow-ups and conflicting tree claims in `PORT.md` and the rolling-baseline report. Record unresolved ancestry under B-003. Never infer a successful port from matching file hashes.
4. Compare hashes for byte duplicates, then changed symbols, hunks, tests and resulting behavior for semantic overlap. Record remaining unique behavior for partially superseded inputs. Deduplication must preserve every original row and dependency.

## 3. Map behavior to owners

Domain reviewers will compare each change with [official v4.96.0](phase-0/official-baseline.md) at the recorded commit, using read-only source references. Record path, line or symbol and revision on both sides. Cross-check the [feature inventory](phase-0/custom-feature-inventory.md), including functionality outside patches, hidden UI and unknown consumers. Use stable feature IDs for many-to-many links.

| Review area | Required evidence per feature |
|---|---|
| Ownership | User-visible behavior, current usage evidence or unknown, source inputs and hunks, target module and contract from the [dependency map](phase-1/dependency-map.md). Include unpatched Gateway, Android and operational dependencies. |
| Fleet | Registrars, middleware, host lifecycle, providers, queries, workers and activity calls. For each essential hook, show why an official API fails, minimum changed symbols, adapter owner, upgrade risk and removal condition. |
| Data | Tables, columns, journals, transactions, locks, IDs, retained artifacts, new schema owner, backfill order, reconciliation, recovery and rollback limits. |
| Dashboard | Route, component, service, permissions, search/sort/pagination, embedded assets and corresponding endpoint. Check direct API use independently of visibility. |
| Android and transport | v151 endpoint, verb, auth, payload omissions, status/error, retries, command IDs, WSS path and frames, reconnect, revocation and device fixture. Cross-link [contracts](phase-1/api-contract-inventory.md). |
| Authorization | Actor or device, team/host boundary, grants, audit, credential lifecycle and denial tests. Trace entitlement effects including slot 0042 and descendants to separate licensing review. Preserve excluded data without adding excluded features. |

## 4. Recommend dispositions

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

## 5. Gate 2 deliverables and acceptance

Propose a patch ledger, ordered lineage index, bidirectional feature/module map, essential-hook register and regression matrix under `docs/phase-2/`. Create them only after authorization. Include evidence references, existing tests, missing fixtures and unresolved owner decisions.

- Maintainer reconciles 124 unique paths, six input groups, per-series counts and every recorded stack reference. Require one primary disposition per input and no unexplained omissions. Mark incomplete comparisons explicitly.
- Domain reviewers trace every required feature to an owner and patch rows or an explained non-patch origin. Require positive, denied, retry, duplicate, failure and recovery cases with expected state, observable result and acceptance threshold or named threshold owner.
- Test reviewers specify [validation](phase-1/test-strategy.md) for native Fleet and AMAPI parity, enrollment and deletion races, v151 contracts, mixed Dashboard roles, wake outage at 600 devices, migration gaps and matched restore. Distinguish historical passes, planned tests and missing evidence.
- Update all four project-control records and present counts, exceptions, licensing holds and proposed dispositions for owner review. Stop at Gate 2. Classification alone cannot authorize replay, implementation, removal or deployment.
