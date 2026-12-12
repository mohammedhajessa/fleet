# Component diagrams

## Current architecture — verified legacy configuration

```mermaid
flowchart LR
  D["DPC and browser"] --> G["Legacy Gateway and origin adapter"]
  G --> F["Patched Fleet and embedded Dashboard"]
  G --> DB[("Shared MySQL fleet schema")]
  F --> DB
  F --> R[("Shared Redis")]
  F --> V[("APK and logs volumes")]
  F <-->|"Native Android Enterprise"| E["Google AMAPI and Pub/Sub"]
```

This is the supplied legacy Compose boundary, not the current production topology. See [Phase 0](../archive/current-runtime-inventory.md).

## Proposed target architecture

```mermaid
flowchart LR
  D["Existing Android DPC v151"] --> F["Fleet v4.96.0 application origin"]
  B["Browser with embedded Dashboard"] --> F
  F --> A["In-process custom modules"]
  F --> C[("fleet_core")]
  A --> X[("fleet_custom")]
  A --> V[("Managed APK artifacts")]
  F <-->|"Typed private transport"| G["Remote Gateway"]
  F <-->|"Native provider only"| E["Google AMAPI and Pub/Sub"]
```

## Dashboard integration

```mermaid
flowchart LR
  W["Pinned Fleet build worktree"] --> Route["Fleet authenticated route and host slots"]
  UI["Isolated custom React features"] --> Route
  Route --> Asset["One embedded Dashboard build"]
  Asset --> Viewer["Existing Fleet browser session"]
  Viewer --> API["Scoped Fleet and custom APIs"]
  Viewer --> WS["Same-origin remote and file WebSockets"]
```

The official SPA already uses lazy routes (e.g. hosts, controls, software), the existing `AppContext`, API client Bearer token and unauthorized handler. Integrate custom pages as lazy modules and reusable UI blocks. Keep authorization server-side; UI gates hide unsafe/inapplicable actions, not grant access. Hook candidates: Add Hosts DPC branch, Host Details/action/monitoring slots, APK catalog routes, remote/file views and profile schedule editor. Use published layout/components and request helpers, with typed custom DTOs. Keep existing labels/paths as applicable, display Employee ID from `assignment_to` only after semantics approval. Test direct URLs, prefix, cross-team visibility, empty/expired session, CSP, load on host lists, and hidden kiosk/passcode/notification presentation. See [ADR-003](../adr/ADR-003.md).

Other diagrams: [Fleet integration, enrollment, commands, wake, Gateway, files and APK distribution](integration-design.md); [module dependencies](dependency-map.md); [DB ownership and host identity](../database/database-architecture.md); [Docker runtime, update lifecycle and recovery](runtime-architecture.md); [production signing](../android/production-release.md).
