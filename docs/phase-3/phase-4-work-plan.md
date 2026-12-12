# Proposed Phase 4 work plan

Gate 3 approval and explicit extraction authorization are prerequisites. Use [the physical ledger](../phase-2/patch-ledger.md), [feature map](../phase-2/feature-map.md), [hook register](../phase-2/integration-register.md) and [acceptance matrix](../phase-2/regression-matrix.md). Android acceptance now compares the experimental build with the v151 reference. No feature or legacy patch is retired by this plan.

| Task | Scope and dependencies | Exit evidence |
|---|---|---|
| P4-01 | Resolve B-007 with independent licensing review before reuse of any mixed input. Establish a clean native comparison and owner-approved fixture, retention and threshold inventory. | TL/TX/TV evidence, fixture revisions and named reviewers. Block unsupported port assumptions under B-003. |
| P4-02 | After 01, implement isolated custom migration journal, reservation, outbox, fencing and reconciliation in disposable fixtures only. Verify least-privilege pools and preflight against exact journals. | TD failure injection, drift rejection, matched restore and concurrency tests. No production migration. |
| P4-03 | After 02, implement E through narrow I1–I4 registration and host resolution. Reconcile conflicts before activation. Add the minimum embedded enrollment UI through I6. | TE/TU/TV including duplicate enroll, deleted hosts, lost replies, mixed teams, native Android and both approved device fixtures. |
| P4-04 | After 03, implement H then M. Validate command idempotency, inventory acknowledgment, list scope and monitoring before W. Introduce only reviewed, scoped Gateway contracts. | TH/TM/TW including total wake loss and reconnect at 600 devices. Retain the source estimate until measured. |
| P4-05 | After 04, isolate A, C and P. Add S and existing K recovery after policy read-back proof. Preserve dormant N data and hidden surface restrictions. | TA/TC/TP/TS/TK/TN. Require catalog authorization, artifact hashes, signed handoff, schedule fallback and retention evidence. |
| P4-06 | After transport and grant approvals, isolate R then F with scoped leases, independent audit and bounded transfers. Complete integrated UI slices. | TR/TF/TU plus mixed outage and revocation tests. Keep P21 reversed. |
| P4-07 | Review every ledger disposition and surviving hook against clean Fleet. Repeat dependency, recovery and combined regression runs. | Produce Gate 4 evidence and unresolved items. Seek explicit owner approval before any retirement or next phase. |

Each slice requires one task branch as needed, atomic commits, tests tied to the exact tree, review before merge and a documented disable or rollback path. Stop the affected slice on entitlement ambiguity, state loss, unauthorized access or native regression. No new services, external infrastructure, production signing or deployment.
