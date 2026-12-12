# Fleet Platform — proposed architecture

[Gate 1 owner review](docs/architecture/architecture-decision-summary.md) · [Phase 2 work plan](docs/archive/reviews.md#classification-mandate)

Gate 2 approved. D-035/036 govern Phase 3. Pin Fleet v4.96.0. Preserve v151 contracts in the new experimental Android build. Historical decisions retain their original status for provenance.

**Recommendation:** Run isolated custom Go modules in the Fleet process through one composition root and a small set of explicit Fleet hooks. Keep the React Dashboard integrated with Fleet, and run Remote Gateway independently. Use one MySQL server with separate `fleet_core` and `fleet_custom` schemas, users and journals. Fleet owns host identity, user sessions, RBAC and native Android Enterprise; custom modules own DPC lifecycle, commands, policies, remote sessions, files and APKs. Gateway owns live transport and has no SQL connection.

| Design area | Where to review |
|---|---|
| Options and evidence | [Assessment](docs/architecture/architecture-assessment.md), [Fleet seams](docs/architecture/fleet-integration-points.md) |
| Service and source boundaries | [Component diagrams](docs/architecture/component-diagram.md), [dependency map](docs/architecture/dependency-map.md), [repository tree](docs/architecture/target-repository-structure.md) |
| Contracts and recovery | [Integration](docs/architecture/integration-design.md), [API inventory](docs/architecture/api-contract-inventory.md), [DB architecture](docs/database/database-architecture.md), [migration strategy](docs/database/migration-strategy.md) |
| Client and supply chain | [DPC contract](docs/android/dpc-v151-compatibility.md), [signing](docs/android/apk-signing.md), [production APK release](docs/android/production-release.md), [security](docs/architecture/security-architecture.md) |
| Operation and proof | [Runtime, updates and recovery](docs/architecture/runtime-architecture.md), [test strategy](docs/testing/test-strategy.md), [risk register](docs/architecture/architecture-risk-register.md) |
| Approval | [Eleven proposed ADRs](docs/architecture/architecture-decision-summary.md), [Gate 1 report](docs/archive/reviews.md#architecture-review) |
