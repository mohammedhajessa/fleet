# Integration design

**Proposed** — [ADR-001](../adr/ADR-001.md), [ADR-007](../adr/ADR-007.md), [ADR-009](../adr/ADR-009.md). The [API inventory](api-contract-inventory.md) preserves device/portal routes; internal operations below are proposed contracts, not existing Fleet methods.

## Fleet Core integration

```mermaid
flowchart LR
  Start["Fleet startup and root mux"] --> A["Custom application composition"]
  Start --> U["Official Fleet services and Android Enterprise"]
  A --> R["Authorized JSON routes and DPC transport bindings"]
  A --> L["Fleet lifecycle and identity adapters"]
  L --> U
  A --> C["Custom modules with separate pools"]
```

**Provider coexistence.** Classify by authoritative Fleet provider data plus the validated DPC mapping; never by Android platform alone or a caller-provided mode. DPC and AMAPI cannot silently take ownership of each other's host or credentials. Fleet is authoritative for host and organizational scope; the DPC registration is authoritative for its expected mode and credential state. Native enroll/Pub/Sub/zero-touch/default-policy path remains enabled per official configuration and entitlement. Scope custom projection and outbound profile/app/device operations to the resolved DPC mapping. Retain DPC policy inputs/status independent of native profiles; adapt allowed targeting reads and editor entry points so native passcode/tooling are not changed.

**Monitoring.** Derive connectivity from the server's receipt time for the last accepted heartbeat, preserving the legacy three-minute freshness window unless changed with approval. Use **Unknown** if there is no trustworthy report, **Offline** when a previously seen device's report passes that window, and **Online** when it is fresh. Show **Owner Role Lost** only on a fresh, explicit loss observation for the expected owner mode. Show last seen, expected mode, and last observed owner state with its timestamp; an omitted or stale owner field cannot establish loss. Track Gateway readiness, command backlog and processing errors separately from device connectivity.

## Android DPC enrollment

```mermaid
sequenceDiagram
  actor U as Operator or user
  participant D as Existing v151 APK
  participant A as Android module
  participant F as Fleet identity adapter
  U->>A: Authorized enrollment preparation
  A-->>U: Provisioning payload and approved APK reference
  U->>D: Android provisioning or existing direct flow
  D->>A: Bootstrap or enroll with existing fields
  A->>A: Reserve token and operation idempotently
  A->>F: Resolve or provision same host identity
  F-->>A: Stable numeric ID and UUID
  A->>A: Commit mapping and activate credential
  A-->>D: Existing response, only after durable activation
```

Scope every call to current team/host and generation. On timeout, resolve the same operation before retrying. Reject cross-provider conflicts; do not auto-re-enroll. [Enrollment consistency](../database/database-architecture.md) covers provisional recovery.

## Heartbeat and command delivery

```mermaid
sequenceDiagram
  participant B as Authorized Fleet operation
  participant A as Android module
  participant M as Custom DB
  participant G as Gateway
  participant D as DPC v151
  B->>A: Issue scoped command
  A->>M: Commit command UUID and wake intent
  A-->>G: Coalesced hint after commit
  G-->>D: Wake hint, if connected
  D->>A: Authenticated heartbeat with observed state
  A->>M: Read pending work and persist eligible receipt
  A-->>D: Existing command and file envelopes
  D->>A: Existing results with command UUID
  A->>M: Apply result once, enqueue projection if needed
  A-->>D: Compatible result acknowledgement
```

Use durable **pending → offered → succeeded/failed** with an optional retry/re-offer window; **expired/cancelled/superseded** stop new offering. Wire maps onto existing pending/acknowledged/error contract. Version each desired policy/app state. A delivery attempt is not proof of execution, and single-active-command rules apply where effects are exclusive. Record operation/create dedupe keys, per-generation result dedupe, attempts, TTL/deadline, audit actor and causation. Retry only classes with known safe reapplication; quarantine ambiguous device side effects rather than repeatedly offering a destructive command. Late/duplicate responses should return the compatible acknowledgement without repeating side effects or elevating authority. Reconcile from full inventory or policy read-back where supported. Explicitly test process death after effect before response; v151 does not provide universal exactly-once execution.

## Wake-channel failure recovery

```mermaid
flowchart TD
  H["Connected: jittered heartbeat and work-triggered drain"] -->|Socket or lease lost| D["Disconnection: fetch eligible work over HTTPS"]
  D --> R["Retry wake registration with jitter and backoff"]
  R -->|Authenticated ready and pending work fetch| H
  R -->|Still disconnected| D
  D --> V["Current v151 source: idle 5 to 6 second polls while unhealthy"]
  D --> T["Target: bounded catch-up, then normal idle pace; fast only with work"]
```

- In the inspected source: healthy idle 60–72 seconds; inventory interval measured from successful acknowledged full report at 900 seconds, with jittered initial phase; local checks every five seconds and a roughly two-second post-work drain. Unhealthy socket uses `minOf(5, configuredSeconds)` plus jitter after a successful HTTP cycle. The server cannot force a longer wait by advertising a larger interval. APK presence of wake references is verified; runtime timing must be measured on the selected binary.
- Target: normal ~60 seconds with jitter; bounded immediate reconnect/resync, then normal pacing while degraded and idle; roughly five-second fast mode only for known pending work with bounded duration; progress via HTTPS even if WSS fails. Restore Gateway readiness quickly, deliver coalesced hints and size-test fallback. Never simulate `ready` while unable to signal or drop compatible requests solely to impose pacing.
- If current v151 timing is confirmed, meeting strict indefinite-offline pacing requires a separate Android approval or an explicit initial-release compatibility exception. [DPC contract](../android/dpc-v151-compatibility.md) records both the gap and regression requirements.

## Remote Gateway communication

```mermaid
flowchart LR
  D["DPC and browser"] <-->|"Existing HTTPS and WSS origin"| R["Fleet application endpoint"]
  R --> A["Authenticate and authorize scoped operation"]
  R <-->|"Bounded typed transport stream"| G["Remote Gateway"]
  G <-->|"Admit, renew, close, status"| A
  A --> C[("Custom durable state")]
```

Fleet-owned route adapter validates exact public paths, methods, viewer origins and device credentials/tickets. It binds the admitted peer to a private typed transport stream to Gateway; this is a narrow application handler preserving WS frame semantics, with no arbitrary HTTP forwarding, new origin configuration, or reverse proxy infrastructure. Gateway runs peer routing, connection epochs, stream ownership, ordering/limits and live state. Prefer short-lived scoped private claims over forwarding public credentials to Gateway. Enforce authenticated private service identity; admit/refresh/close only requested host/session/action. Refresh grants with fresh RBAC data and revoke on lifecycle/team changes; fence lost peers and reconnect by session UUID/epoch. Media frames are ordered per lane; no implied ordering across lanes or across reconnect. Gateway restart clears in-memory peers; new admission reads authoritative session state, and wakes catch up via durable work. Validate cost of the same-origin bridge for long-lived upgraded connections and Fleet native path latency. If this contract fails on v151, revisit boundary at a gate; a separate publicly reachable Gateway URL cannot by itself satisfy fixed wake paths.

| Transport failure | Expected behavior and validation |
|---|---|
| Wake hint is delayed, duplicated or lost | Keep committed work eligible; coalesce hints and let HTTPS retrieve pending work. Check queue age and receipt deduplication after reconnect. |
| Gateway or private stream restarts mid-session | Fence the old epoch, close affected sockets, reacquire admission and reconcile the latest committed state. Verify wake replay and that late results cannot revive a closed lease. |
| Authorization data unavailable or scope changes | Deny new admission or renewal that requires it; expire or revoke active grants, close both peer ends and record the reason. Measure closure latency under an unavailable control path. |
| File receiver slows or a lane reaches capacity | Limit queue bytes and frame retention, throttle or close the affected transfer, and reconcile its outcome. Verify heartbeat, command and remote input latency while other streams stay active. |

## File transfer architecture

```mermaid
flowchart LR
  UI["File Explorer"] --> P["Fleet file authorization and audit"]
  P --> Q[("Durable request and status")]
  Q --> H["Queued metadata via heartbeat"]
  UI <-->|"Scoped live stream"| G["Gateway file lane"]
  G <-->|"Device and viewer frames"| D["Device storage"]
  G -. "Outcomes and transfer audit" .-> P
  H --> D
```

Use separate wake/control, video and file lanes with independent bounded queues, deadlines and concurrency. Keep only small metadata in durable file requests; stream bulk bytes, don't store them in Redis or SQL. Enforce path/root/type/size/role, scope/expiry, chunk sequencing/hash, complete vs cancelled outcome and bounded resume. Per-peer overload must throttle/shed affected transfers without starving control, heartbeat, or other viewers. Test live listings, cached/queued availability and mixed authorized peers.

## APK distribution

```mermaid
flowchart LR
  Admin["Authorized APK operator"] --> Repo["Validate and record package metadata"]
  Repo --> Files[("Immutable APK bytes")]
  Repo --> Cmd[("Targeted installation command")]
  Cmd --> D["DPC catalog or command fetch"]
  Files --> D
  D --> Outcome["Correlated installation outcome and inventory"]
```

Separate provisioning APK and app catalog bytes. Preserve APK IDs/version fields, SHA-256, file download/integrity, assignment precedence and result mapping. `apk-management` owns desired assignment while observed installed state comes from device inventory. Use scoped download, restart-aware staging, integrity and referenced-byte retention. Production DPC signing happens separately.
