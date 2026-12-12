---
name: database-ownership-and-migrations
description: Enforce Fleet/custom database ownership, safe MySQL migrations, and recoverable data operations.
---
# Database Ownership and Migrations

Use for schema, SQL, migrations, data ownership, synchronization, or restore planning.

1. Identify whether data belongs to Fleet or the custom platform.
2. Fleet schema is migrated only by Fleet.
3. Custom schema is migrated only by the custom migration engine.
4. Use separate database users and least-privilege grants.
5. Do not add custom tables/columns to Fleet schema as a shortcut.
6. Do not put Fleet tables in custom migrations.
7. Avoid cross-database foreign keys; store stable external IDs.
8. Use idempotent migrations and transactions where supported.
9. Prefer expand/contract migrations.
10. Test from the actual previous schema, not only an empty database.
11. Document locks, backfills, compatibility windows, and rollback limits.
12. Verify backup before production migration.

**Output:** schema owner, migration ID, forward/recovery strategy, compatibility, data-loss risk, tests, and rollback limits.

**Never:** migrate production without approval and verified backup.
