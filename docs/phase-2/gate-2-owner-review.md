# Gate 2 owner review

**Decision pending.** Recommend accepting the [Phase 2 classification](phase-2-final-report.md) and [feature migration map](feature-map.md) as planning inputs with the following holds. No historical stack is proposed for installation.

## Confirmed owner constraints

Use official Fleet v4.96.0 and preserve the selected DPC v151 bytes, application ID and protocol. Prefer isolated in-process modules, embedded Dashboard, separate Gateway, separate schema ownership and prebuilt MySQL and Redis. Build only required application images. Existing signing is experimental. No production signing. D-032 defers Git activation to the independent implementation repository. CI/CD, OpenBao, separate Sandbox, reverse proxy, external network administration and Custom Notifications remain excluded.

## Proposed decisions for approval

1. Accept the [124 dispositions](patch-ledger.md), including four slot-04 mount variants, and the staged extraction order. Preserve required behavior until corresponding [acceptance cases](regression-matrix.md) pass. No patch retirement is authorized.
2. Accept the [minimal integration boundaries](integration-register.md) and [consistency model](dependencies.md) for foundation design. Confirm any outstanding [ADR decisions](../phase-1/architecture-decision-summary.md) individually. No separate Custom API is justified by this review.
3. Preserve official entitlement enforcement. Refer the seven licensing inputs to independent review. Keep reversed ACK behavior, proxy and historical migration overrides out of implementation.
4. Confirm the [Phase 3 foundation scope](phase-3-work-plan.md). Decide separately whether to authorize Phase 3 and creation of the independent sibling repository.

## Holds carried forward

| Blockers | Required evidence or owner choice |
|---|---|
| B-002/003 | Preserve checkout drift. Require bound ancestry, CF9 and P60 treatment and one validated result before relying on a port. Clean official foundation can be considered separately. |
| B-004/005/010 | Identify deployed environment and installed signer. Confirm Assignment-To semantics, device matrix, same-origin transport and load thresholds. The 100–120 requests/s estimate for 600 devices is source-derived. |
| B-006/008 | Obtain representative schema, journals, retention and hidden/API-only requirements. Prove paired restore, revocation and orphan handling before migration. |
| B-007 | Obtain independent licensing determination before any affected reuse. |
| B-009 | Gate 2 approval and explicit Phase 3 authorization are both required before repository creation. |

**Stop at Gate 2.** Record the owner's approval or amendments, and record Phase 3 authorization separately. Neither approval implies permission for production operations, remote pushes or release.
