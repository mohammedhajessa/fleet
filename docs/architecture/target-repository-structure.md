# Proposed repository tree

**Proposed** — filesystem layout for later approved work. Phase 1 only writes docs and governance; make directories when real files are introduced.

```text
fleet-platform/
├── AGENTS.md
├── README.md
├── ARCHITECTURE.md
├── CONTRIBUTING.md
├── FLEET_PLATFORM_IMPLEMENTATION_PLAN.md
├── .gitignore
├── .gitmodules
├── update.sh
├── deploy.sh
├── project-control/
│   ├── DECISIONS.md
│   ├── STATUS.md
│   ├── WORK_LOG.md
│   └── BLOCKERS.md
├── upstream/
│   └── fleet/                    # Exact official v4.96.0 Gitlink
├── custom/
│   ├── backend/
│   │   ├── app/
│   │   ├── contracts/
│   │   ├── adapters/
│   │   │   ├── fleet/
│   │   │   ├── identity/
│   │   │   └── authorization/
│   │   └── modules/
│   │       ├── android/
│   │       ├── remote/
│   │       ├── file-management/
│   │       ├── apk-management/
│   │       ├── policies/
│   │       └── monitoring/
│   ├── dashboard/
│   └── services/
│       └── remote-gateway/
├── patches/
│   ├── integration/
│   ├── essential/
│   ├── compatibility/
│   ├── licensing-review/
│   ├── series.yaml
│   └── patch-manifest.yaml
├── android-dpc/                  # Existing organization; no Phase 1 relocation
├── database/
│   ├── custom/
│   │   ├── migrations/
│   │   ├── schema/
│   │   ├── seeds/
│   │   └── fixtures/
│   └── test/
├── deployment/
│   ├── compose.yaml
│   ├── docker/
│   │   ├── fleet.Dockerfile
│   │   └── remote-gateway.Dockerfile
│   ├── configs/
│   └── .env.example
├── update-engine/
│   ├── discovery/
│   ├── preparation/
│   ├── patches/
│   ├── build/
│   ├── validation/
│   ├── deployment/
│   ├── rollback/
│   ├── approvals/
│   ├── manifests/
│   └── reports/
├── backup/
│   ├── scripts/
│   └── validation/
├── monitoring/
│   ├── healthchecks/
│   ├── metrics/
│   ├── dashboards/
│   └── log-config/
├── tests/
│   ├── unit/
│   ├── integration/
│   ├── contracts/
│   ├── e2e/
│   ├── compatibility/
│   ├── migration/
│   ├── security/
│   ├── upgrade/
│   └── load/
├── skills/
└── docs/
    ├── architecture/
    ├── development/
    ├── operations/
    ├── android/
    ├── adr/
    ├── archive/
    ├── database/
    ├── patches/
    ├── testing/
    ├── installation.md
    ├── configuration.md
    ├── operations.md
    ├── backup-restore.md
    └── upgrade-rollback.md
```

Under Option A no `custom-backend.Dockerfile`; it is conditional on a reviewed change to Option B. Stage isolated Go source in the controlled worktree using a validated module/layout decision; validate Fleet imports/dependency direction rather than relying on directory copy magic or a `replace` pointing at a mutable submodule. Use Go package identifiers compatible with Go naming rules within the proposed directory layout. Stage React sources with approved assets/tests, retaining the upstream `.gitlink` tree. Store signed APKs, live DB volumes, service private keys, signed approvals with sensitive content and release artifacts outside Git; commit public provenance and sanitized procedures. Maintain `fleet-old-resourse/` and Phase 0 as historical evidence.
