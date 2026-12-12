---
name: backup-and-restore
description: Create and verify consistent backups/restores for Fleet/custom databases, APKs, files, configuration, and release artifacts.
---
# Backup and Restore

Use for backup scripts, restore, retention, recovery planning, production updates, or rollback.

1. Inventory all persistent state and ownership.
2. Back up Fleet DB and custom DB separately.
3. Back up APKs, uploaded files, and persistent artifacts.
4. Capture release manifest and required configuration securely.
5. Ensure the backup set is consistent with the database snapshot.
6. Encrypt/protect backups; never commit them to Git.
7. Verify checksums and backup completion.
8. Perform restore tests in a controlled test target.
9. Document recovery point/time objectives and manual steps.
10. Verify a recent restorable backup before deployment.

A backup script is not complete until restore validation succeeds. Do not delete the only known-good backup.
