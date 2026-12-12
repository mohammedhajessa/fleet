# Phase 0 — Current state and source provenance

Audit date: 2026-12-12. This is a read-only audit of `fleet-old-resourse/`. Paths in the evidence below are relative to that directory unless otherwise stated. **Source** means observed in files or Git objects; **historical** means a retained build, validation record, or runbook account; **UNKNOWN** means no current environment or field-use evidence. Source wiring is not evidence that a feature is in use on the target VM.

## Review index

| Report | Contents |
|---|---|
| [Official v4.96.0 baseline](official-baseline.md) | Verified release identity and initial upstream overlap assessment |
| [Patch inventory](patch-inventory.md) and [input manifest](patch-manifest.json) | Patch order, exact hashes by reference, replacements, affected subsystems, tests, and licensing |
| [Custom feature inventory](custom-feature-inventory.md) | Backend, Dashboard, Gateway, Android and Fleet integration boundaries; ownership and regression requirements |
| [Android DPC inventory](current-dpc-inventory.md) | Enrollment, package/signing compatibility, device policy, transport, lifecycle and test evidence |
| [Runtime inventory](current-runtime-inventory.md) | Docker, dependency and data locations, operational tooling, backup, restore, rollback and production evidence |
| [Database inventory](database-inventory.md) | Schema, migrations, data ownership, and recovery dependencies |

These are the implementation plan's five inventory deliverables, plus database and patch evidence, under the user-requested `docs/phase-0/` path.

## Git and independent source identities

| Identity | Local evidence |
|---|---|
| Workspace/agent pack | Workspace root and pack are not Git repositories. The distribution is the parent repository of the legacy Fleet submodule. |
| Distribution checkout | Branch `integration/fleet-native-ci`, HEAD `f3eac862e3bc093353295126b9a86c56dd6a8044`, tree `70b91ed7f5f87523da1606b0bcd87ff0f0e9ee77`. Status: 40 unstaged modified entries, 29 untracked entries, and one staged-plus-dirty entry (`fleet`). |
| Committed `fleet` Gitlink | `git ls-tree HEAD fleet`: `da7f44c4c8045e6d62991e8b636db2760b6e8bfd`. The historical pin in `patches/series.json` identifies a main commit rather than a stable release. Its object is absent in the local shallow clone; the [official commit record](https://api.github.com/repos/fleetdm/fleet/git/commits/da7f44c4c8045e6d62991e8b636db2760b6e8bfd) confirms tree `e1966285305d27d104a28230f894870cc685ddb3`. |
| Index `fleet` Gitlink and on-disk Fleet HEAD | Both `7e7d17b75abd7a81f8320ca75531b47f0933bc1b`, detached with tree `95fe27e2ae65107b2abefa1c761f180632d618a1`. The [official v4.94.1 tag ref](https://api.github.com/repos/fleetdm/fleet/git/ref/tags/fleet-v4.94.1), HEAD subject and working baseline manifest agree. No local tag objects. |
| Submodule metadata | `.gitmodules` declares `fleet` with `https://github.com/fleetdm/fleet.git`; `git -C fleet config --local --get remote.origin.url` matches. Recursive status shows `-7e7d17b…` while direct Git commands resolve the shallow checkout; the parent submodule registration is not equivalent to a missing source directory. No nested Gitlinks in the v4.94.1 official tree. Direct status reports three iOS `.mobileconfig` paths; worktree content diff on those paths failed on Windows with `Function not implemented`. Tree objects were used for comparisons; the three paths' content differences remain UNKNOWN. |
| Legacy working source baseline (historical for the new platform) | Untracked `compatibility/baseline.json` pins the same v4.94.1 official commit/tree and patched tree `3581cdec039730eaa0ec3c4415e58b5d97cec33f`. The latter resolves from local custom commit `f71cb963f40c393d03d8851c710610262048e1cd`; its first-parent chain contains 66 commits above the official base. Saved audit records and local objects agree. It is not the committed parent Gitlink or evidence of installed production. |
| Owner-selected implementation and initial-release baseline | Official **v4.96.0**, tag `fleet-v4.96.0`, commit `74050d0ebf40a13febb3b1a1d9273072a9a9a9a0`, tree `0eaee3e0aad2b1bb0749015d01bb8c738f58275b`. Verified through official public metadata and Git ref lookup. The new platform Gitlink is deferred; no legacy pin moved. |
| Historical custom target | `patches/series.json` identifies the original 51-slot line ending at `a8b27c31d140bd08db5188d1cbce118ca697b41d`, tree `aafcb5f853cf1db34258929cfff5c31d1620a56b`. |
| Actual production Fleet commit, version, image and DPC | UNKNOWN. See [runtime evidence](current-runtime-inventory.md#environment-evidence). A `ready` alias and a `production`-named lab are insufficient. |

The on-disk upstream checkout and the patch series are consequently different evidence sources. Study official startup from its commit object and customized behavior from the pinned custom Git objects and diffs. The official-to-effective comparison reports **335 changed paths**, including 119 conventional Go/JS/TS test paths; the historical manifest contains 296 file/blob entries, which describe a different tree. The retained build/preparation refs are under `refs/fleet-custom/` within the Fleet Git repository. The working edits cover the staged Fleet pin, baseline/target port and security patches, Docker/SDK and locks, operator scripts and tests, plus DPC Gradle, networking/trust, enrollment and test changes. These are review inputs; none were staged, committed or normalized in this audit.

`fleet-android-status-source.zip` is a source snapshot: 8 regular files, all byte-identical to their paths in `f71cb963…`. It covers host monitoring projection, types, host table, status calculation and its test. It is not an extra patch, APK, or divergent source to merge. ZIP SHA-256: `484eba0917b51f07c03c48c17641d0b0e116a9c0bf644b48359e452826b52d53`. `.state/` provides historical build workspaces, replay records, validation receipts/logs and one lab backup.

The hidden evidence contains two historical distribution Git bundles (heads `2227234dfd32…` and `de126ec8a614…`); a scratch repository in `.state/android-v1-validation/tmp/v4941-evidence/integrated-test-tmp/all-security/source/` has a populated index but no commit at `HEAD`; and `.state/workspaces/20261210222445-6fde73/fleet/.git` does not resolve as a Git worktree in this copy. None is a third authoritative working source repository. The archive also contains validation APKs, SBOMs, package/toolchain receipts and earlier patch experiments; see the [patch](patch-inventory.md) and [DPC](current-dpc-inventory.md) reports. Signing and PKI material, passwords, and private configuration are referenced by role only.

## Architecture and dependency map

```text
Dashboard browser ── Fleet session/RBAC ─────────────────┐
Android DPC ── HTTPS device API (identity + credential) ──┴─ Gateway :8080 ── Fleet Go server :8080
Dashboard and DPC ── same-origin /remote/ws/* ─────────────── Gateway relay ──┐        │
                                                                           │        ├─ embedded React Dashboard
                                                                           ├─ MySQL `fleet` ── Fleet + DPC tables/journals
                                                                           │        ├─ Redis (shared Fleet runtime)
                                                                           │        └─ persisted APKs, logs, mounted keys
                                                                           └─ process-local connections/leases
Official Android provider (AMAPI) ── Fleet Android service/reconciler ── Google AMAPI/Pub/Sub
```

- **Official Fleet:** `fleet/cmd/fleet/serve.go` is the Go composition root. The official process initializes license, MySQL, Redis, service/auth middleware, Android/Enterprise service, Fleet API/router, SPA and cron lifecycle. `server/service`, `server/fleet`, `server/datastore/mysql`, `server/worker`, `frontend`, `orbit`/Fleet agent, and `cmd/fleetctl` are distinct source boundaries. Official Android routes and AMAPI/Pub/Sub enrollment, policy and worker handling remain separate from the custom client provider. The custom DPC is `android-dpc-app/`, not the upstream `fleet/android/` project.
- **Patched Fleet:** In `f71cb963…:cmd/fleet/serve.go`, the DPC is constructed with Fleet's datastore, Redis key/value helper and service dependencies, and `dpc_service.GetRoutes` is passed to the existing `service.MakeHandler` (near lines 548 and 953). A DPC configuration-update page mounts separately in the root mux. The DPC also intersects Fleet's host and device lifecycle, software projection, activity, profile/label evaluation and cron jobs. Most server customization is compiled from `server/mdm/android/dpc/`, `server/datastore/mysql/`, `server/fleet/`, `server/service/`, `server/authz/`, `server/worker/` and `ee/`; `patches/` and `compatibility/` supply that code.
- **Dashboard:** Existing React/TypeScript router, sessions/permissions and service entities serve the custom host detail/actions, device status and inventory, remote/file tools, DPC enrollment/QR, APK catalog and policy scheduling. Build stages use Yarn Classic (`packageManager` 1.22.22 at the visible pin), Jest/TypeScript and webpack, then Go embeds the assets. No separate Dashboard or Custom API deployment is shown by the Compose files.
- **Gateway:** `scripts/gateway.go` is the Compose entry point. It imports Fleet's patched `server/mdm/android/dpc/remote` Go package, opens the same MySQL database as Fleet, and routes the existing same-origin contract. The historical `cmd/fleet-remote-gateway` and `cmd/fleet-dev-proxy` are present in the patched tree; the supplied Dockerfile compiles `scripts/gateway.go` rather than either of those commands. The relay depends on MySQL and Fleet data/authorization on the server side, and Dashboard and DPC wire contracts on the client side. The adapter opens no Redis connection.
- **Persistence:** One Fleet migration owner and one MySQL schema today in the Compose configuration. The Android store has a Go interface/wrapper but enrollment transactionally writes Fleet and custom records. Host details query both, the Gateway queries both, and policy scheduling uses Fleet-owned profiles. Extracting SQL tables alone would break those contracts.
- **Operators and builds:** Python stdlib orchestration and shell entrypoints use local Git, Docker/Compose and versioned manifests; the Android builder uses Gradle and the Android SDK and has independent signing/approval. The historical GitLab assets and external ingress instructions are source context outside the target scope.

## Evidence for Phase 1 (no ADR decision)

| Boundary candidate | Evidence in its favor | What must be proven |
|---|---|---|
| Register custom modules in the Fleet process | `MakeHandler` already accepts route registrars; the DPC reuses Fleet request context, RBAC, Android services and scheduling. Comparable bounded-context composition exists in the Fleet startup. Preserving the existing origin and Dashboard session is straightforward in the current structure. | One composition hook alone cannot replace current transaction, projection, cleanup and worker changes. Identify supported seams and ensure a distinct custom schema/user and no domain code writes Fleet tables. Preserve health, worker lifecycle and migration behavior without broad internal imports. |
| Separate Custom API | Gateway is already a separate process, the DPC and Dashboard have HTTP contracts, and pure domain logic, commands and artifacts are separable. | Verify supported Fleet APIs/events for host UUID/ID creation and lifecycle, MDM provider/ownership, profile/label targeting, software projection, RBAC and activity. An API for the custom behaviors in the patched server is not evidence of an official equivalent. Preserve device identity, existing URLs/session semantics and retry consistency across the DB boundary. |

An eventual integration patch may still be needed for host/provider registration and projection, Dashboard mount/routing, profiles or authorizer/worker hooks. The candidate ownership map is provisional. No patch retirement or architectural selection was made.

## Gate 0 review

Please confirm which installation and historical deployment records represent the actual target; which hidden or API-only workflows are relied upon; the Employee ID format and Dashboard location; published and installed APK signers/versions; Fleet entitlement authorization; and which artifacts and external stores belong in the recovery set. Missing current production and device evidence, a dirty legacy baseline, and differing v4.96.0 candidate records are tracked in [project-control/BLOCKERS.md](../../project-control/BLOCKERS.md). Phase 1 begins only after owner approval.
