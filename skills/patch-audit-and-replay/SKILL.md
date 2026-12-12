---
name: patch-audit-and-replay
description: Inventory, classify, verify, and strictly replay custom patches against pinned Fleet revisions.
---
# Patch Audit and Replay

Use when auditing, extracting, replaying, or retiring patches.

1. Enumerate actual patch files and order; never assume a remembered patch count.
2. Record ID, purpose, changed paths, hash, feature, dependencies, tests, DB/API impact, and licensing/security impact.
3. Classify each patch: `EXTRACT`, `KEEP`, `REFACTOR`, `REPLACE`, `UPSTREAM`, `LICENSE_REVIEW`, or `BLOCKED`.
4. Verify each patch against its original base.
5. Replay deterministically against the target pinned source.
6. Stop at the first unexpected conflict.
7. Do not auto-skip, rewrite, or force-apply a failed patch.
8. Prove behavior equivalence before retiring a patch.
9. Update the manifest and regression tests.

**Output:** machine-readable manifest and evidence-backed human report.

**Never:** force replay with automatic three-way merge, delete a patch based on appearance, or mix licensing changes into ordinary feature extraction.
