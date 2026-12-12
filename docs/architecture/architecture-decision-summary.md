# Gate 1 owner review

**Decision requested** — Approve or amend ADR-001 through ADR-011, then separately authorize the [Phase 2 classification plan](../archive/reviews.md#classification-mandate). All 11 records remain **PROPOSED**. Neither decision authorizes implementation or release.

## Confirmed owner direction

Use official Fleet v4.96.0 and unchanged Android DPC v151. Prefer isolated modules compiled into Fleet, minimal core edits and an integrated Dashboard where practical. Keep Gateway independently deployable. A separate API needs a verified technical requirement. Separate schema and migration ownership. Use official prebuilt MySQL and Redis and build only required applications.

Exclude GitLab CI/CD, OpenBao, separate Fleet Sandbox deployments, reverse proxy infrastructure, external network administration, custom Notifications and unrequested features.

## Recommendations and evidence

**F** identifies [official Fleet source](fleet-integration-points.md) at `74050d0ebf40a13febb3b1a1d9273072a9a9a9a0`. **L** identifies files under `fleet-old-resourse/`. **H** identifies the [historical patched tree](../archive/patch-manifest.json) at commit `f71cb963f40c393d03d8851c710610262048e1cd`. Evidence establishes integration constraints. Runtime acceptance remains open.

| ADR | Recommended decision | Supporting source and implication |
|---|---|---|
| [001](../adr/ADR-001.md) | Compile modules into Fleet. Register once and isolate Fleet types in adapters. | F `cmd/fleet/serve.go:905–906`, `server/service/handler.go:141–150,236` expose registration. `server/service/endpoint_utils.go:143–175` supplies identity middleware. |
| [002](../adr/ADR-002.md) | Keep the client origin in Fleet and forward authorized streams privately to Gateway. | L `compose.yaml:36,82`, `scripts/gateway.go:59` show the previous listener boundary. [v151 paths](../android/dpc-v151-compatibility.md) constrain routing. Prove prefix handling and isolation under load. |
| [003](../adr/ADR-003.md) | Embed lazy Dashboard pages with host, enrollment and profile entries. | F `frontend/router/index.tsx:166–226`, `frontend/services/index.ts:58`, `server/service/frontend.go:25–54` supply route, client and asset integration. |
| [004](../adr/ADR-004.md) | Transfer sealed, tested image archives and verify platform, digest and loaded image identity. | L `Dockerfile:12,34,52,83` assembles assets and binaries. `scripts/ops.py:1230` checks identity. Local metadata alone cannot identify deployed bytes. |
| [005](../adr/ADR-005.md) | Capture both schemas, files, configuration and release identities together. Rehearse a matched restore. | L `scripts/ops.py:1109,1294` and `scripts/production.py:659` show schema gating and restore dependencies. Target recovery remains unproven. |
| [006](../adr/ADR-006.md) | Reserve enrollment durably, bind host ID and UUID, then activate and reconcile. | H `server/datastore/mysql/android_dpc.go:1016,1076,1193,1246` couples token, host, device and MDM writes in one transaction. Splitting ownership creates partial failures. |
| [007](../adr/ADR-007.md) | Dispatch native AMAPI and DPC separately through a provider adapter. | F `server/mdm/android/service/handler.go:12–29`, `server/datastore/mysql/android.go:41,255,1655` depend on native Android state. Preserve native processing. |
| [008](../adr/ADR-008.md) | Adapt the backend to the selected bytes. Defer production signing. | [Binary manifest and resources](../android/dpc-v151-compatibility.md) identify v151 and `Assignment-To`. L `android-dpc-app/app/src/main/res/values/strings.xml:12,30` corroborates wording. |
| [009](../adr/ADR-009.md) | Commit commands before wake. Bound resource use during wake outages. | L Android `HeartbeatService.kt:104,145–154,333–341` schedules fallback independently of work. [Outage validation](../testing/test-strategy.md) must determine actual capacity. |
| [010](../adr/ADR-010.md) | Compare exact journals before choosing an import or upgrade path. | F `server/goose/up.go:54–84` and [table and data migration floors](../database/migration-strategy.md) show why a maximum ID cannot prove completeness. |
| [011](../adr/ADR-011.md) | Extract domain logic and justify each retained core hook with a test. | [Historical series and receipts](../archive/patch-inventory.md) show 66 recorded v4.94.1 entries and conflicting v4.96.0 port evidence. No automatic carryover. |

## Proposed deployment and ownership

One VM runs four [Compose services](runtime-architecture.md). Build `fleet` with `deployment/docker/fleet.Dockerfile` and `remote-gateway` with `deployment/docker/remote-gateway.Dockerfile`. Pin official `mysql` and `redis-fleet` images by digest. Embed the Dashboard and run bounded workers inside Fleet. Gateway owns live transport without SQL access.

The [complete target tree](target-repository-structure.md) places immutable source in `upstream/fleet/`, isolated modules, contracts and adapters in `custom/backend/`, UI in `custom/dashboard/`, Gateway in `custom/services/remote-gateway/`, and reviewed hooks in `patches/`. Keep Android intact. Separate deployment, update, backup and test tooling.

[Required Fleet hooks](fleet-integration-points.md) cover startup, authenticated routes and raw WebSockets, team and host authorization, host creation and deletion, provider dispatch and Dashboard entries. Extend search, software, policy and activity projections only where additive APIs fail parity. Preserve the official migration runner.

Fleet alone migrates `fleet_core` and owns hosts, RBAC and native MDM. Custom migrations under `database/custom/` own `fleet_custom` identity bindings, commands, policies, sessions, grants and artifact metadata. Use [separate transactions and reconciliation](../database/database-architecture.md).

## Client limits and owner decisions

Selected artifact under L is `.state/android-v1-validation/tmp/v4941-evidence/android-standalone-151-signed.apk`. SHA-256 verified on 2026-12-12 is `15d614f2c4a16856e03e051857d7455a556e0ca0ae7993b007f1ab2bdaac72d2`. Preserve `com.fleet.dpc`, receiver, identity and wire contracts. Experimental certificates are acceptable for tests without permanent retention. No key creation, APK changes or signing.

- **Now** — Approve or amend the ADRs and specify whether the existing English field represents Employee ID, including uniqueness and Dashboard placement. Separately authorize Phase 2.
- **Before release** — Measure the exact APK. Source suggests 100–120 heartbeat requests/s across 600 devices during widespread wake loss, even idle. If confirmed, require a scoped exception or separately approved Android change. Approve [signing and cohort transition](../android/production-release.md), recovery objectives, transfer channel and deployment separately.
- **Still open** — [B-002 through B-010](../../project-control/BLOCKERS.md) cover historical drift, port provenance, production inventory, client behavior, migration and restore, licensing, hidden consumers, approval and transport isolation. No operational readiness claim follows from design review.
