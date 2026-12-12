---
name: testing-and-regression
description: Build layered test coverage for Fleet modules, Android DPC, migrations, compatibility, and approximately 600 devices.
---
# Testing and Regression

Use when changing behavior, extracting a patch, changing an API/schema, preparing a release, or validating scale.

Test layers: unit, contract, integration, end-to-end, Android build/lint/device, migration/upgrade, security, load/resilience.

1. Capture current behavior before refactoring.
2. Define regression risks and acceptance tests.
3. Test success, failure, timeout, retry, duplicate, and reconnect paths.
4. Test current and target schemas.
5. Test supported Android versions/OEMs.
6. Test heartbeat with jitter and fast mode only for pending work.
7. Test reconnect bursts and durable command retrieval.
8. Test concurrent Remote sessions and file transfers.
9. Measure resource use and latency at the approximately 600-device target.
10. Record exact commands, environment, and results.

No-Sandbox clarification: do not create a separate full Fleet Sandbox deployment. Temporary test databases/containers and isolated source worktrees are allowed.

**Output:** test matrix, commands/results, coverage gaps, regressions, performance measurements, and blockers.
