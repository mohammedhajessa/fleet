# Agent Skills for the Fleet Platform

These are repository-local skill instructions for coding agents. They are not external services or CI jobs.

Read `AGENTS.md` and `FLEET_PLATFORM_IMPLEMENTATION_PLAN.md` first. Then load the skills relevant to the task. For cross-domain work, load all applicable skills.

| Skill | Use when |
|---|---|
| `fleet-upstream-management` | Fleet source, releases, Git submodules |
| `patch-audit-and-replay` | Patch inventory, classification, strict replay |
| `modular-backend-architecture` | Modules, adapters, contracts, process boundaries |
| `android-dpc-engineering` | DPC, Device Owner, enrollment, policies, APK compatibility |
| `docker-compose-production` | Dockerfiles, Compose, images, volumes |
| `database-ownership-and-migrations` | MySQL schemas, ownership, migrations |
| `remote-gateway-reliability` | WebSockets, wake, durable commands, remote/file transport |
| `security-engineering` | Threat modeling, auth, authorization, secrets, licensing security |
| `testing-and-regression` | Tests, compatibility, resilience, 600-device load |
| `manual-release-and-rollback` | Manual update check, preparation, deployment, rollback |
| `backup-and-restore` | Backup, restore, retention, recovery |

Skills never override owner-approved scope, `AGENTS.md`, or the main implementation plan.
