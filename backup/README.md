# Fleet Platform Backup, Restore & Recovery Validation

This directory implements consistent backup, integrity verification, controlled restore, and isolated restore validation per `FLEET_PLATFORM_IMPLEMENTATION_PLAN.md` Section 11.

## Consistent Recovery Set

Every backup directory (`backup-<YYYYMMDD-HHMMSSZ>[-<label>]/`, mode `0700`, stored strictly **outside Git**) captures:

| File | Ownership / Content |
|---|---|
| `fleet_core.sql.gz` | Official Fleet schema (`--single-transaction --routines --triggers --events --hex-blob`) |
| `fleet_custom.sql.gz` | Isolated custom schema (`fleet_custom`, `001`–`022` + `platform` journal) |
| `dpc_apps.tar.gz` | Persistent `dpc_apps` Docker volume (uploaded Android APK catalog binaries) |
| `dpc.apk` | Copy of active signed Android DPC APK (when `DPC_APK_FILE` exists) |
| `config-metadata.json` | Redacted runtime configuration metadata (**zero plaintext secrets**) |
| `release-manifest.yaml` | Active release manifest (when supplied) |
| `backup-manifest.json` | Schema versions, table counts, image IDs, and artifact digests |
| `SHA256SUMS` | SHA-256 verification list covering every artifact in the directory |

> **Secrets & TLS certificates:** Production `.env` and IAM-issued TLS private keys are **never** placed inside Git or unencrypted `config-metadata.json`. Back up `/etc/fleet-platform/.env` separately in your organization's approved encrypted storage, and re-obtain TLS certificates from your IAM/OpenBao PKI on disaster recovery.

## Commands

### 1. Create and verify a backup
```bash
./backup/backup.sh \
  --env-file /etc/fleet-platform/.env \
  --out /var/backups/fleet-platform \
  --keep 7
```
`backup.sh` automatically runs `backup/verify.sh` before declaring success and never deletes the last known-good backup (`--keep >= 1`).

### 2. Verify an existing backup
```bash
./backup/verify.sh --backup-dir /var/backups/fleet-platform/backup-20261226-180000Z
```

### 3. Run an isolated restore validation test (zero impact on production/lab)
```bash
./backup/test-restore.sh \
  --backup-dir /var/backups/fleet-platform/backup-20261226-180000Z \
  --receipt /var/backups/fleet-platform/restore-validation.json
```
Starts a temporary `--network none` disposable MySQL 8.4 container, restores both SQL dumps + `dpc_apps.tar.gz`, verifies every table count, journal SHA-256, and sample read query, emits a `restore-validation.json` receipt, and destroys only the temporary container.

### 4. Controlled restore (explicit approval required)
```bash
./backup/restore.sh \
  --backup-dir /var/backups/fleet-platform/backup-20261226-180000Z \
  --env-file /etc/fleet-platform/.env \
  --approve-restore RESTORE-fleet-platform
```
Stops `fleet` and `remote-gateway`, preserves Docker volumes (never runs `down -v`), restores `fleet_core` + `fleet_custom` + `dpc_apps`, and reconciles least-privilege runtime grants matching the restored tables without applying newer forward migrations.

## Retention, Off-VM Copy & RPO/RTO Targets

- **On-VM retention:** Keep at least **7 daily backups** (`--keep 7`) plus pre-deploy backups taken automatically by `./deploy.sh`.
- **Off-VM copy:** Encrypt and replicate verified backups off the VM (for example via `gpg --symmetric` or `age` + `rsync`/`scp` to your organization's backup server) after every daily run and before every release.
- **Target RPO:** ≤ 24 hours (daily automated cron/systemd timer of `backup/backup.sh`) and **0 minutes before planned releases** (pre-deploy backup enforced by `./deploy.sh`).
- **Target RTO:** ≤ 30 minutes on a healthy VM using `backup/restore.sh` + matching pinned release images.
