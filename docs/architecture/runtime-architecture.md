# Docker runtime, release and recovery

**Proposed** — single VM. This service list follows proposed Option A ([ADR-001](../adr/ADR-001.md)); reconsider only if the approved boundary or measured operational needs change. No Compose or Dockerfile has been created.

## Runtime Docker components

```mermaid
flowchart LR
  Clients["Managed devices and browser"] -->|"HTTPS and WSS: proposed 443 to 8443"| Fleet
  subgraph VM["One VM — Docker Compose"]
    Fleet["Fleet with modules and embedded Dashboard"] <-->|"Private authenticated transport: proposed TCP 9443"| GW["Gateway"]
    Fleet -->|3306 private| M[("Official MySQL")]
    Fleet -->|6379 private| R[("Official Redis for Fleet")]
    Fleet --> APK[("Persistent APK artifacts")]
  end
```

| Service/process | Image, placement and readiness | Resource and lifecycle boundary |
|---|---|---|
| `fleet` | Custom image from verified v4.96.0 + controlled worktree, module registration and embedded React Dashboard. Publish only the configured application listener; propose host TCP `443` → Fleet TLS `8443` for HTTPS and WSS. Actual host binding/origin UNKNOWN. Official Fleet initialization needs MySQL and Redis. | Run non-root where compatible, read-only root with bounded tmpfs and controlled mounts. Check native health/version and separate readiness for custom HTTP (core access, custom journal and queue) and transport (authenticated Gateway ready). Bound Fleet and custom SQL pools and handlers; Gateway loss leaves native HTTP and DPC heartbeat available if their own dependencies are healthy. |
| `remote-gateway` | Separate custom image; propose private TCP `9443` for Fleet-initiated mutually authenticated TLS streams carrying the typed transport and control contract in both directions. No published listener, DB, Redis, APK-volume, browser-auth key or Docker-socket mount. | Own readiness includes listener, authenticated Fleet connectivity and admission capacity; liveness detects process/loop stall. Cap open peers, per-host/module stream counts, transfer bytes, per-peer buffers/reservations, timers and CPU/RAM. |
| `mysql` | Official supported, reviewed pinned image. One internal `3306`, separate schemas and users; persistent named volume or approved durable host path. Health uses authenticated local readiness and checks migrations separately. | Independent owner migration credentials, measured connection budget, storage/IO headroom and graceful shutdown. Do not initialize a blank production datastore on absent volume. |
| `redis-fleet` | Official reviewed pin; internal `6379`, auth and strict grants; persistence aligned with Fleet needs and approved recovery contract. | Bound memory/maximum client count and test eviction/failover behavior. Custom work does not share Fleet Redis; initial custom queue is MySQL, socket state is memory. An independent `redis-custom` is conditional on a measured need, not part of this proposal. |

Use private Compose networks allowing only required paths between application, Gateway and data services; don't publish internal DB/cache ports. Document mandated AMAPI/other upstream dependencies as application protocols, not infrastructure configuration. Pin exact OCI manifests/digests per VM platform (including official base images); verified support/version/digests are unavailable until VM and image review. Retain APK volume, DB volume, chosen cache state, required logs and encrypted configuration outside Git; read-only provisioning APK and public metadata mounts; facility for bounded tmp storage. `depends_on` health ordering is only startup assistance ([Docker Compose](https://docs.docker.com/compose/how-tos/startup-order/)); use runtime timeouts/reconnect and explicit post-migration schema readiness. Set CPU, RAM, FD, MySQL pool and storage constraints from soak/restore benchmarks rather than importing legacy lab caps. Record restart and graceful-shutdown results. No separate Dashboard, Custom API, worker container by default; tasks are lifecycle-managed in Fleet. If required later, a worker can reuse the Fleet/backend image with a distinct approved entrypoint.

**Restart and shutdown.** Propose `unless-stopped` for the four long-lived services and no automatic restart for migration/recovery jobs. Use authenticated, low-cost local probes; failed readiness blocks the affected traffic and release gates, rather than restarting the stack. On planned shutdown, stop new Fleet stream/command claims, complete bounded commits, close/drain tracked upgraded connections and let clients reconnect. Shut down the Gateway after stream drain or its deadline, then quiesce datastore clients before stopping MySQL/Redis. Set Compose stop grace periods above measured clean drain/flush times; if interrupted, recover from persisted queue, expiry and lease epochs. Use separate control and bulk transport connections or prove equivalent isolation under saturated TCP and slow peers.

## Build and image transfer

Build on a controlled host with exact Git commit/tree and reviewed application worktree, patch order + SHA-256, module source commit, Go/dependency lock, pinned build stages and reproducible build recipe. Official v4.96.0 `go.mod` declares Go 1.27.3; its `package.json` declares Node `^24.10.0` and Yarn Classic `1.22.22` package manager. Approve supported patch/toolchain pins and base manifests after reviewing exact platform and graph. Build Fleet Dashboard/backend and Gateway once; do not rebuild v151 by default. Record exact OCI manifest and image config digests, materialized archive SHA-256, optional signatures, SBOM, security validation and test receipts. Include both migration histories/expected sets, APK package/admin/version/signer/hash, accepted limitations, and backup/recovery conditions.

Prefer reviewed **offline archive transfer** via a trusted operator channel without registry dependency. Preserve OCI metadata and measurements in the release manifest. If using Docker `image save`/`load`, bind the archive SHA-256 and exact loaded local image config/platform; registry repo digests may be absent from `load`. If manifest-digest enforcement is needed, use a verified OCI export/import tool or a separately approved existing registry; do not replace one digest type with another. Verify identities before and after transfer and after start. No VM build or auto-pull by floating tag. [Docker archive reference](https://docs.docker.com/reference/cli/docker/image/save/).

## Manual update lifecycle

```mermaid
flowchart LR
  K["Operator runs update.sh check"] --> I["Read installed record and official metadata"]
  I --> Impact["Review impact report"]
  Impact --> A["Approval 1: prepare exact revision"]
  A --> P["Isolated strict replay, integrate, build and test"]
  P --> Q["Manifest and immutable release artifacts"]
  Q --> B["Approval 2: deploy exact release"]
  B --> H["Verify backup, migrate, deploy and test VM"]
  H --> R["Record active release and recovery evidence"]
```

`./update.sh check` compares installed and baseline records with official release notes; reports API/RBAC/schema/Android/license/module and patch risks without fetching into active Git, building, migrating, deploying or scheduling a background check. `./update.sh prepare --version <version>` requires explicit approval first; resolve public tag to exact commit/tree, worktree replay without three-way fallback, integrate only reviewed patches, verify compatibility and emit immutable manifest or stop on conflict. `./deploy.sh --release <release-id>` requires independently bound production approval for exact VM/release/maintenance/migrations and device readiness. Verify identity, capacity, backup/restore proof and recovery plan; run each owner's approved migrations, apply exact images, run end-to-end VM smoke/pilot, and record results. No automatic transfer-to-deploy handoff.

## Backup and rollback

```mermaid
flowchart TD
  W["Approved coordinated writer freeze and checkpoint"] --> B["Core DB, custom DB, files and release recovery set"]
  B --> V["Checksums, encrypted off-VM copy and isolated restore proof"]
  V --> D["Approved deploy and VM validation"]
  D --> I["Incident: preserve pending state and newer writes"]
  I --> C{"Compatible schemas, files and APK contract?"}
  C -->|Verified yes| R["Approved image and configuration rollback"]
  C -->|No or unknown| F["Approved forward fix or paired restore into separate storage"]
```

Separate logical DB exports at one quiescent checkpoint; verify journal, structural schema, counts and artifact reverse references after restore. Include byte hashes for provisioning APK/assigned APKs and any persistent managed-file uploads, required application configuration, Fleet encryption and the separate configured device update signing/TLS keys where applicable, provenance, VM coordinates and prior image manifests. Store private recovery material encrypted under owner custody off-VM; APK production signing key lives in a separate offline recovery process. Reconcile Redis's ephemeral state, outbox leases, keys and durable results after restore. Measure RPO/RTO, define retention and practice restoration from the approved representative snapshot before any production cutover. Following partial/incompatible DDL, preserve newer records and restore both matching DBs and files or apply a reviewed forward fix. Keep pending marker/status; no automatic volume deletion/active database overwrite. No backup or restore ran in this phase.
