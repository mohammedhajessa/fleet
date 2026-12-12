# Gate 3 owner review

**2026-12-12 · Foundation submitted for approval**

Gate 2 authorized foundation work and an experimental Android build. The independent repository is on feature/platform-foundation. Review is pending. No merge, milestone tag, push or deployment has occurred. The local project and Fleet submodule have no configured Git remotes. The public source URL is recorded in .gitmodules.

## Recommendation

Accept the foundation for future incremental extraction subject to [open holds](../../project-control/BLOCKERS.md). Keep the four-service design with customized Fleet and embedded Dashboard, independent Remote Gateway, official MySQL and Redis. No application image, live route, migration or production service was introduced. The first hook remains a guarded registration contract. Native entitlements are unchanged.

## Revision and verification evidence

Each commit has a Task trailer. See `git log --reverse --format='%h %s %b'` on this branch. Automated checks and local source inspection are complete. Independent code review and owner approval remain pending.

| Task | Revisions | Verified result |
|---|---|---|
| P3-01 | 07ad662, 7c613f0, e363ba4 | Independent root and ignore checks, imported decisions, reports and skills. Official fleet-v4.96.0 tag, commit, tree, fsck and mode-160000 Gitlink agree. Four native packages passed. |
| P3-02 | acdcb22, 71c3be9 | Explicit overlay and dependency checks. Fleet owns server/platform, so the isolated custom module stages at server/fleetcustom. No legacy patches. |
| P3-03 | 4ae0904 | Typed config, timeout, cancellation, operator/device authorization and redacted audit tests passed. |
| P3-04 | 94eb1e7 | Fake adapters exercised provider separation, duplicate registration, stale and ambiguous identity. Scoped projection, activity and transport ports compile. |
| P3-05 | 5a12d74 | Separate pool, account and journal requirements, simulated lost reply, duplicate reservation, revocation fence, historical gap and mismatched restore rejection passed. |
| P3-06 | 0454f50, 1feb4b6, 46162c0, 1821462, 04b3e47, 8534a59 | 220 Android source files imported. Only versionCode changed. Protocol and route fixtures, offline signing and APK checks passed. [Build details](android.md) and [manifest](android-release-manifest.json). |
| P3-07 | Tested 04b3e473f2e1c4d948783c4df84122bfb5061a69 | Seven Python tests passed. Four custom Go packages passed independently and in a disposable Fleet checkout. Clean archive repeat passed dependency checks, tests, formatting and vet with 88.6% aggregate statement coverage. Later commits add evidence and documentation. |

## Reproduction and limits

- Follow [foundation checks](../../README.md#foundation-checks). Verified Gitlink `74050d0ebf40a13febb3b1a1d9273072a9a9a9a0`, tree `0eaee3e0aad2b1bb0749015d01bb8c738f58275b`. Native smoke command in a clean source archive was `go test -mod=readonly -count=1 ./pkg/rawjson ./pkg/str ./pkg/secure ./server/contexts/token`. No full Fleet or frontend build was performed.
- Go 1.27.3 linux/amd64 archive SHA-256 `65efbc80fdc1fa2cd2631cad5b481777a68e8725f34e89f50fc6ac714e379b40`. Verified backend tree `b9014f65d3c1f5319b62a0eea1b321c18c7b9618`. Overlay index SHA-256 `d6fe7e53e99d84950d599cf72d6cfd29fbc265a25efbb9ee29d5740105b3f8b4`. Composed tests ran with GOPROXY off. Pin and clean-state checks passed before and after. The isolated archive repeat used `go test -count=1 -coverpkg=./... -coverprofile=coverage.out ./...` and `go tool cover -func=coverage.out` in custom/backend.
- Debug and release each passed 758 JVM tests. Both lint runs had zero errors and 43 warnings. Instrumentation compiled offline. Experimental v152 changes certificate and explicitly uses system trust. No physical device testing, in-place upgrade, live AMAPI, real WSS or load qualification. The 600-device estimate remains unmeasured.
- The [classification holds](../phase-2/integration-register.md) remain. No reliance on conflicting historical port claims. Simulations do not establish transactional safety, interoperability or matched production restore.

## Decision requested

Review the isolated source layout, trust and signing limits, contracts, unresolved evidence and [Phase 4 proposal](phase-4-work-plan.md). Approve or amend Gate 3 for the submitted revision. Authorize Phase 4 separately. No tag before approval and no automatic deployment.
