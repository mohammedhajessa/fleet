# Fleet Platform Manual Update & Deployment Engine

Manually operated release lifecycle per `FLEET_PLATFORM_IMPLEMENTATION_PLAN.md` Section 10. Zero CI/CD, zero automatic deployments, zero in-place edits to `upstream/fleet`, and zero 3-way patch merges.

## Two-Stage Approval Model

| Stage | Command | Approval Required | Side Effects |
|---|---|---|---|
| **Check** | `./update.sh check` | None (read-only) | None. Prints & optionally saves impact report outside Git. |
| **Prepare** | `./update.sh prepare --version <v> --approve-prepare <REF> --out <dir>` | **Approval 1** | Runs strict anchor checks, unit/contract/boundary tests, builds immutable images, emits `release-manifest.yaml` + 6 reports outside Git. **Never deploys.** |
| **Deploy** | `./deploy.sh --release <manifest> --env-file <path> --approve-deploy <REF> ...` | **Approval 2** (must differ from Approval 1) | Verifies manifest & image IDs, runs `preflight.sh`, takes & verifies pre-deploy backup, runs `prepare-db.sh`, starts approved images, checks `/healthz`, writes receipt. |
| **Rollback** | `./deploy.sh --rollback --release <prev-manifest> --env-file <path> --approve-rollback <REF> [--backup-dir <dir>]` | **Owner Rollback Approval** | Refuses image-only downgrade if live `fleet_core` or `fleet_custom` schema differs from previous release; restores matching verified backup first when required. |

## Quick Examples

```bash
# 1. Read-only upstream check
./update.sh check --out /var/lib/fleet-platform/reports

# 2. Approval 1: Prepare release candidate (never deploys)
./update.sh prepare \
  --version v4.96.0 \
  --approve-prepare D-066-prepare \
  --out /var/lib/fleet-platform/releases \
  --release-id v4.96.0-rc1 \
  --apk /var/lib/fleet-platform/dpc/fleet-dpc-release.apk \
  --dashboard /path/to/dashboard-node-modules \
  --go /usr/local/go/bin/go \
  --go-cache /var/cache/go

# 3. Approval 2: Deploy verified release candidate (separate approval)
./deploy.sh \
  --release /var/lib/fleet-platform/releases/v4.96.0-rc1/release-manifest.yaml \
  --env-file /etc/fleet-platform/.env \
  --approve-deploy D-067-deploy \
  --backup-root /var/backups/fleet-platform \
  --restore-evidence /var/backups/fleet-platform/restore-validation.json
```

See also [deployment/README.md](../deployment/README.md) and [backup/README.md](../backup/README.md).
