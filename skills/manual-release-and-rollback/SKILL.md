---
name: manual-release-and-rollback
description: Operate the manually approved Fleet update lifecycle: check, prepare, build, validate, deploy, and rollback.
---
# Manual Release and Rollback

Use for release checks, update preparation, patch replay, image packaging, deployment, or rollback.

Two separate approvals are mandatory:
- Approval 1: prepare a new release.
- Approval 2: deploy it to the production VM.

Commands:
```bash
./update.sh check
./update.sh prepare --version <fleet-version>
./deploy.sh --release <release-id>
```

`check` reads installed version/commit, checks official release metadata, and creates an impact report. It must not change source, submodule pointer, DB, containers, or production state.

After Approval 1, `prepare` fetches exact source, creates an isolated worktree, strictly replays patches, builds images, runs tests/migration checks, and produces immutable digests plus a release manifest. It does not deploy.

After Approval 2, verify manifest and backup, confirm maintenance window, run migrations by owner, deploy exact images, run health checks, and record results.

Rollback must assess schema compatibility and restore matching databases/files when required. An image-only rollback is not sufficient after incompatible schema changes.

No GitLab CI/CD, automatic deployment, or full Sandbox Fleet deployment.
