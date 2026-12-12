# Git workflow

D-035 activates this policy exclusively here. Use main for approved revisions, develop for integration and temporary feature/* branches for isolated work. Phase 3 uses feature/platform-foundation. Use atomic Conventional Commits with a Task trailer. Record exact tests, reviewers, risks and results. Require review before merge and explicit owner approval for each gate. Annotate only approved implementation milestones on actual commits. Never backfill historical tags. Version platform releases independently and include source, tests, artifact hashes and upstream pin in manifests.

No project remotes, pushes, CI/CD or production credentials. Keep secrets, keys, employee data, backups, build outputs and APKs out of Git. Store local APKs under artifacts/ and track their sanitized manifests. Review staged paths and content. Keep the official Fleet Gitlink immutable. Compose only in isolated disposable directories. Never change historical repositories.
