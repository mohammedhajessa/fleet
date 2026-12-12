# Phase 0 — Official initial-release baseline: Fleet v4.96.0

The owner selected official Fleet **v4.96.0** for the new platform and its initial release ([D-024](../../project-control/DECISIONS.md)). Verification date: 2026-12-12.

| Item | Verified value and source |
|---|---|
| Official origin | `https://github.com/fleetdm/fleet.git` |
| Published stable release | [`fleet-v4.96.0`](https://github.com/fleetdm/fleet/releases/tag/fleet-v4.96.0), published 2026-11-24 01:37:19 UTC. [Release API](https://api.github.com/repos/fleetdm/fleet/releases/tags/fleet-v4.96.0): draft and prerelease are false. |
| Exact tag/commit | [`refs/tags/fleet-v4.96.0`](https://api.github.com/repos/fleetdm/fleet/git/ref/tags/fleet-v4.96.0) points directly to commit `74050d0ebf40a13febb3b1a1d9273072a9a9a9a0`. A read-only `git ls-remote --tags` against the official origin returned the same SHA. |
| Exact source tree | [`0eaee3e0aad2b1bb0749015d01bb8c738f58275b`](https://api.github.com/repos/fleetdm/fleet/git/trees/0eaee3e0aad2b1bb0749015d01bb8c738f58275b), from the [official Git commit API](https://api.github.com/repos/fleetdm/fleet/git/commits/74050d0ebf40a13febb3b1a1d9273072a9a9a9a0). GitHub reports commit signature verification `valid`. |
| Local tree/initial Gitlink | No v4.96.0 tag/commit object in the local shallow legacy clone. Verified via remote metadata, with selected source paths read by full commit SHA. `upstream/fleet` in the new platform is not pinned in Phase 0. |

## What official v4.96.0 already supplies

The following comparisons reference the official commit, not a prior port or a patched v4.94.1 tree. They are source findings, not claims of functional equivalence or final patch dispositions.

| Area | Official v4.96.0 evidence | Initial treatment of legacy customization |
|---|---|---|
| Android management and provisioning | `cmd/fleet/serve.go` registers the official Android service and Enterprise/AMAPI service. `server/mdm/android/service/handler.go` exposes `/android_enterprise` enrollment/zero-touch operations. The Add Hosts Android panel already serves BYOD and company-owned provisioning. Official release adds a setup passcode step for qualifying profiles and changes zero-touch extras. | Retain official AMAPI paths including default policies and new passcode flow. The DPC provisioning provider, Employee ID/assignment, signed APK, existing Android client identity and device contracts require custom logic plus a narrow enrollment/host integration. |
| Profile and app management | `server/mdm/android/service/profiles.go` reconciles host profiles with AMAPI; `server/datastore/mysql/android.go` has per-fleet default-policy state and profile redelivery fencing. `server/fleet/android.go` rejects variables in passcode profiles. | Reuse existing official AMAPI validation, default-policy reconciliation and core host targeting where compatible. A separate custom schedule package path was absent at the official commit. Extract DPC policy translation/time windows/device exceptions, and retain only verified integration with profile CRUD, targeting and status. |
| Host status and UI | Official Android management, Fleet host/MDM status and Dashboard routing exist, but the custom status calculator path `frontend/utilities/androidHostStatus.ts` was absent. The official main router registration contains no `dpc_service.GetRoutes` call. | Preserve device-reported owner/last-seen state and assignment via `monitoring`/`android`, with a targeted host projection and a Dashboard entry adapter. Verify native host status features before deciding any replacements. |
| Remote / files / APKs | The custom DPC service handler and relay paths and the standalone `SoftwareDpcAppsPage` were absent in commit-scoped reads. The official release's `fleetd-android-v1.5.0` is distinct from the installed custom `com.fleet.dpc` app. | Extract custom sessions, file protocol/audit, durable commands and APK catalog/storage as candidates; retain site-specific Fleet authorization and host/application linkage via adapters. No equivalent native contract for these features was established. |
| License | Official `ee/server/licensing/licensing.go` returns Free for an empty key and validates signed claims for supplied keys. | Separate historical licensing behavior from ordinary extraction. Keep the official entitlement path in the architecture unless separately authorized; do not carry slot 0042 implicitly. |

The [historical v4.96.0 input assessment](patch-inventory.md#what-exists-and-what-was-applied) records 19 replacements and nine follow-ups on disk, mismatched historical result/tree references and missing current inherited-stack review bindings. Those inputs are evidence of prior compatibility work, not the new platform's starting source. Re-check any reusable change against the official pin and preserve the behavior through the smallest reviewed integration or independent module. Gate 1 remains necessary for the process boundary; Gate 2 remains necessary for final per-patch dispositions and tested upstream equivalents.

No source fetched into Git, submodule/Gitlink modified, patch replayed, release built or deployment attempted. Future advances from this baseline require the approved manual check, preparation and separate deployment approvals.
