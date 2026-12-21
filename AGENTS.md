# AGENTS.md — Fleet Platform Agent Operating Instructions

This file is mandatory for every coding agent working in this repository.

## 1. Read Before Acting

At the start of every session, read in this order:

1. `AGENTS.md`
2. `FLEET_PLATFORM_IMPLEMENTATION_PLAN.md`
3. `project-control/DECISIONS.md`
4. `project-control/STATUS.md`
5. `project-control/WORK_LOG.md`
6. `project-control/BLOCKERS.md`
7. The relevant skill files under `skills/`

Do not begin implementation until the current phase, task, prerequisites, and approval status are clear.

## 2. Mission

Maintain and incrementally refactor the existing customized Fleet platform while preserving required behavior, data, device enrollment, and Android DPC compatibility. The implementation plan is the primary reference for scope, architecture, phases, and acceptance criteria.

### Mandatory initial Fleet baseline

- The first Fleet Platform release must use official Fleet **v4.96.0**, tag `fleet-v4.96.0`, commit `74050d0ebf40a13febb3b1a1d9273072a9a9a9a0`, tree `0eaee3e0aad2b1bb0749015d01bb8c738f58275b`, from `https://github.com/fleetdm/fleet.git`.
- Phase 0 verifies and documents this identity only. Record the exact pin in the new platform's `upstream/fleet` Gitlink only after the inventory and architecture are reviewed and the applicable work is approved. Never change the legacy Gitlink as part of this.
- Use `fleet-old-resourse/`, including v4.94.1 and the prior v4.96.0 port, as historical evidence. Compare against official v4.96.0 and preserve required behavior through supported upstream capabilities, extracted modules or narrowly scoped integration patches. Do not replay the legacy stack as the starting implementation.
- Subsequent version changes use the manual approval workflow. Preserve DPC identity and wire compatibility, and keep licensing changes in separate authorization review.

## 3. Non-Negotiable Scope

Do not design or implement:

- GitLab CI/CD, Runners, Pipelines, or GitLab Registry integration.
- Automated production deployments.
- A separate Fleet Sandbox deployment.
- Nginx/reverse proxy, DNS, firewall, NAT, or external network administration.
- OpenBao or external secrets-management integrations.
- Custom Notifications.
- Kubernetes.
- Unrequested features.

Do implement and maintain:

- Official Fleet source integration.
- Isolated custom modules, adapters, and contracts.
- Android DPC and backend integration.
- Remote Gateway.
- File and APK management.
- Custom policies and monitoring.
- Fleet/custom database separation.
- Docker Compose runtime on one VM.
- Manual update, build, test, deploy, backup, restore, and rollback tooling.

### Mandatory initial Android DPC baseline

D-036 supersedes the v151 deployment baseline. Preserve com.fleet.dpc, the receiver and protocols. Build the imported source with experimental signing only. Keep keys outside Git and retain artifacts locally under artifacts/. v151 is compatibility evidence only.

## 4. Safety Rules

- Never edit `upstream/fleet` directly.
- Never force a patch through with automatic three-way merge.
- Never delete a feature before an equivalent replacement passes regression tests.
- Never delete Docker volumes or run `docker compose down -v`.
- Never run production migrations or deploy without explicit approval.
- Never deploy automatically after build.
- Never change Android package ID, signing identity, device identity, or enrollment behavior without an approved migration plan.
- Never commit secrets.
- Never claim a test, backup, restore, or deployment succeeded without evidence.
- Stop and report blockers rather than making risky assumptions.

## 5. Approval Model

There are two separate manual approvals:

1. **Preparation approval:** required before fetching/preparing a new Fleet version, replaying patches, building release images, and generating a release candidate.
2. **Production deployment approval:** required before backup/migrations/Compose update on the real target VM.

A normal `check` operation does not authorize preparation or deployment.

## 6. Required Agent Skills

Read the matching skill before a task:

- Fleet source/release work: `skills/fleet-upstream-management/SKILL.md`
- Patch inventory/replay: `skills/patch-audit-and-replay/SKILL.md`
- Module boundaries/adapters: `skills/modular-backend-architecture/SKILL.md`
- Android DPC: `skills/android-dpc-engineering/SKILL.md`
- Docker/Compose: `skills/docker-compose-production/SKILL.md`
- Schema/migrations: `skills/database-ownership-and-migrations/SKILL.md`
- WebSocket/remote commands: `skills/remote-gateway-reliability/SKILL.md`
- Security review: `skills/security-engineering/SKILL.md`
- Tests/load/regression: `skills/testing-and-regression/SKILL.md`
- Update/deploy/rollback: `skills/manual-release-and-rollback/SKILL.md`
- Backup/restore: `skills/backup-and-restore/SKILL.md`

For cross-domain tasks, read all relevant skills. Skills do not override the project plan or owner approvals.

## 7. Session Protocol

### Start

Start in the Fleet Platform Git root. Confirm the repository, branch, HEAD, Fleet Gitlink and checked-out Fleet revision with read-only Git commands. Inspect staged and unstaged diffs and list non-ignored untracked paths. Read the records in section 1. Confirm the specific owner decision, task, permitted paths and side effects before a write. If the task or approval is ambiguous, stay read-only and resolve it. A tool approval, old session, work log or Git tag cannot grant project authority.

Acquire the WSL writer lock before editing files, the index or Git refs. Use the same lock for linked worktrees and Windows-launched clients. Other sessions may inspect a stable snapshot read-only. Follow the [writer lock and handoff procedure](docs/development/git-workflow.md#writer-lock-and-handoff).

### Checkpoint during work

Update the task entry in `project-control/WORK_LOG.md` after a meaningful change or test, before a long job and before handing off. Record the task ID, decision reference, HEAD, affected paths and staging state, job ID or verified result, open issue and exact next action. Update status, decisions and blockers when their contents change. Use small reviewed commits on the authorized feature branch. Preserve partial work in the existing checkout, including its index, unstaged edits and untracked files.

Run long builds and tests as [detached WSL jobs](README.md#detached-validation-jobs) over immutable inputs. Record a result only when its receipt matches the inputs and expected outputs. Keep credentials, raw logs, keys, private snapshots and sensitive artifacts outside Git, tool transcripts and shared reports. Publish sanitized results and hashes.

### Handoff and recovery

Stop edits and confirm tool children with write access have stopped before releasing the lock. Record any continuing detached validation job and its private receipt location or job ID. The next agent re-reads owner decisions, compares the checkpoint with Git and the worktree, and checks for active writers and jobs. If evidence disagrees, preserve all changes and resolve the discrepancy before writing. Never reset, clean, stash or apply a snapshot merely to make the handoff clean. Review existing artifacts with read-only commands before resuming or rerunning a job.

### Physical-device and historical-parity requirements

For every applicable work package, inspect the actual historical implementation in `fleet-old-resourse/` at the selected source revision and relevant patches before changing behavior. Compare routes, payloads, database mappings, Dashboard controls, device contracts and tests with the running candidate. Preserve historical functionality within the approved isolated architecture; do not invent replacement workflows, fabricated inventory values or new requirements.

The dedicated OnePlus OPD2415 tablet (ADB `65ef32ec`) is the physical test device for development. Mobile MCP, ADB and scrcpy are development-only tools. Routine UI, app, configuration, debugging, Logcat and end-to-end acceptance operations are authorized without repeated approval. Factory reset, bootloader or OS modification, unauthorized APK replacement, and credential-bearing tunnel tests still require their separate conditions. Use the physical device for applicable acceptance; use synthetic devices only for concurrency, negative, scale or unsafe-to-reproduce cases. Verify tunnel capture and sensitive logging settings before transmitting credentials.

Build and run the actual WSL candidate for applicable acceptance. Verify the device through its real workflow and the running Dashboard, correlate the observed result with scoped APIs, database state and redacted logs, and record the result against the tested build. A local Android reading, synthetic request or source comparison does not alone establish physical-device or Dashboard acceptance.

All custom Dashboard features must follow Fleet's native design system. Use the closest native surface as the layout reference; reuse Fleet components, shared SCSS and theme tokens, responsive grids, typography, spacing, status indicators, tooltips and date formatters. Do not copy native styles or create a parallel design system. Verify the result in the running Dashboard at wide and narrow widths in light and dark modes.

## 8. Phase Control

Work only on the current approved phase in `FLEET_PLATFORM_IMPLEMENTATION_PLAN.md`. Do not skip phase gates. Do not begin feature extraction before Phase 0 inventory and Phase 1 architecture decisions are reviewed.

Gate 3 is approved under D-041. Use main, develop and temporary feature/* only. Follow the [Git workflow](docs/development/git-workflow.md). Complete and review the continuity protocol before Phase 4. Owner authorization is required for extraction and production work under their applicable approvals.

## 9. Architecture Caution

The owner supports in-process modules in principle. ADR-001 compares the options below. A separate API requires verified technical need and a revised owner decision.

- Custom packages registered in-process in Fleet through one minimal call.
- A separate Custom API process using supported Fleet APIs/contracts.

Use recorded ADR decision states when classifying dependencies. Escalate unresolved decisions in the Gate 3 review.

## Documentation policy

Follow [the implementation plan](FLEET_PLATFORM_IMPLEMENTATION_PLAN.md) and the four project-control files. Update the existing component or responsibility document. Do not create phase directories or separate progress and gate reports. Add a document only when technically necessary. Preserve evidence and validate links after moves. Record decisions once, cite Git commits and approved milestone tags, and give gate summaries directly in the response.
