# Custom modules and dependencies

**Proposed.** Business logic imports custom contracts/domain types. Only Fleet adapters import Fleet services/types. Data repositories implement module interfaces against their owned schema. Use the existing process lifecycle; modules do not import the Gateway, each other's SQL tables, the Dashboard, or Android source.

| Module | Owns | Dependency direction |
|---|---|---|
| `android` | Enrollment, assignment, device credentials/lifecycle, management state, inventory ingestion, durable device command ledger | Fleet identity/host adapter, custom repositories; supplies authenticated device context and command port to peers |
| `remote` | Sessions, role-scoped grants, lifecycle/terminal audit | Consumes identity/authorization and command port; exposes restricted transport operations to Gateway |
| `file-management` | Grants, requests, bounded file results, audit | Identity/authorization, optionally Android work port; Gateway handles live transport; device owns actual files |
| `apk-management` | Uploaded bytes/metadata, catalog, distribution/assignments and outcomes | Artifact store, Android command port, Fleet team/host refs and optional authorized inventory projection |
| `policies` | DPC definitions, schedule, desired-vs-observed revisions and results | Fleet authorized profile/team/label reads, Android command/results contract; official AMAPI is independent |
| `monitoring` | Accountable status (Online, Offline, Owner Role Lost, Unknown), last seen/expected/observed, app/Gateway/command metrics | Reads summarized state/events through ports; no business writes or notification pipeline |

Use explicit dependency injection at one custom composition root; avoid interface-per-helper abstraction. Resolve a cycle between policy/app reconciliation and commands via injected domain operations/custom outbox; never let handler order define correctness. Event priority and stale generation handling are in [integration](integration-design.md). An outbox trigger is coordination data; product Notifications are excluded.

## Custom module dependencies

```mermaid
flowchart LR
  App["Custom application"] --> Android["Android"]
  App --> Remote["Remote"]
  App --> File["Files"]
  App --> APK["APK catalog"]
  App --> Policy["Policies"]
  App --> M["Monitoring"]
  Remote --> C["Custom identity and command ports"]
  File --> C
  APK --> C
  Policy --> C
  C --> Android
  Android --> F["Fleet adapters"]
  Policy --> F
  APK --> F
  M --> S["Summaries and operational metrics"]
  G["Gateway transport"] --> T["Private transport contract"]
  T --> Remote
  T --> File
```
