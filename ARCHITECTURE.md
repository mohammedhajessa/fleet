# Fleet Platform — proposed architecture

[Gate 1 owner review](docs/phase-1/architecture-decision-summary.md) · [Phase 2 work plan](docs/phase-2-work-plan.md)

Gate 2 approved. D-035/036 govern Phase 3. Pin Fleet v4.96.0. Preserve v151 contracts in the new experimental Android build. Historical decisions retain their original status for provenance.

**Recommendation:** Run isolated custom Go modules in the Fleet process through one composition root and a small set of explicit Fleet hooks. Keep the React Dashboard integrated with Fleet, and run Remote Gateway independently. Use one MySQL server with separate `fleet_core` and `fleet_custom` schemas, users and journals. Fleet owns host identity, user sessions, RBAC and native Android Enterprise; custom modules own DPC lifecycle, commands, policies, remote sessions, files and APKs. Gateway owns live transport and has no SQL connection.

| Design area | Where to review |
|---|---|
| Options and evidence | [Assessment](docs/phase-1/architecture-assessment.md), [Fleet seams](docs/phase-1/fleet-integration-points.md) |
| Service and source boundaries | [Component diagrams](docs/phase-1/component-diagram.md), [dependency map](docs/phase-1/dependency-map.md), [repository tree](docs/phase-1/target-repository-structure.md) |
| Contracts and recovery | [Integration](docs/phase-1/integration-design.md), [API inventory](docs/phase-1/api-contract-inventory.md), [DB architecture](docs/phase-1/database-architecture.md), [migration strategy](docs/phase-1/migration-strategy.md) |
| Client and supply chain | [DPC contract](docs/phase-1/dpc-v151-compatibility.md), [signing](docs/android/apk-signing.md), [production APK release](docs/android/production-release.md), [security](docs/phase-1/security-architecture.md) |
| Operation and proof | [Runtime, updates and recovery](docs/phase-1/runtime-architecture.md), [test strategy](docs/phase-1/test-strategy.md), [risk register](docs/phase-1/architecture-risk-register.md) |
| Approval | [Eleven proposed ADRs](docs/phase-1/architecture-decision-summary.md), [Gate 1 report](docs/phase-1/phase-1-final-report.md) |
