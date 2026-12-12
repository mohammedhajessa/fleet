# Phase 3 work plan — platform foundation

> Current scope under D-035/036 supersedes the earlier Gate 2 hold and binary-only guidance below. v151 is reference evidence only. Use a fresh experimental build from imported source. No production signing or deployment.

**Planning only.** Stop at Gate 2. Record the owner's acceptance of patch dispositions and the feature migration map, then obtain explicit authorization to begin Phase 3. Neither workflow approval nor completion of analysis authorizes repository creation.

## Work package 1 — independent repository and Git activation

This is the first work of Phase 3. Apply the [approved Git workflow](../development/git-workflow.md) exclusively to the new `fleet-platform/` sibling. The sequence below is prospective.

1. Verify and reference both owner decisions, the approved scope and assigned task IDs. Stop if either authorization is missing.
2. Resolve the intended path and inspect parent, sibling, symlink, worktree and repository boundaries. Stop on existing content or ambiguous ownership. Never repurpose the workspace root, planning pack or legacy checkout.
3. Create `fleet-platform/` and initialize an independent Git repository with `main` as its initial branch. Verify the repository root and independent Git metadata. Do not copy any historical `.git` file or directory.
4. Prepare the approved foundation and `.gitignore` before staging. Check ignored paths and staged content for credentials, keys, employee data, dumps and runtime artifacts. Review the initial atomic foundation commit, then establish `develop` from that commit. Create task branches only as needed.
5. Import approved governance, architecture, ADRs, reports, documentation and implementation plans from the planning pack through explicit file selection. Preserve historical phase labels, decision dates and evidence references. Review links, provenance and sanitized contents before the documentation commit. Never tag Phases 0–2 retroactively.
6. Verify the [official baseline](../phase-0/official-baseline.md). Configure `upstream/fleet` from `https://github.com/fleetdm/fleet.git` at tag `fleet-v4.96.0`, commit `74050d0ebf40a13febb3b1a1d9273072a9a9a9a0`, tree `0eaee3e0aad2b1bb0749015d01bb8c738f58275b`. Stop on any mismatch. Review `.gitmodules` and the mode-160000 Gitlink in a separate pin commit. Leave upstream clean and immutable.
7. Record each task, commit, test or inspection result, reviewer and approval in the implementation project. Verify review-before-merge, feature isolation, milestone eligibility and independent release manifest traceability. Keep project remotes, pushes, CI/CD and deployment inactive.

Suggested atomic subjects are `chore(project): initialize platform repository`, `docs(architecture): import approved architecture decisions` and `build(upstream): pin official Fleet v4.96.0`. Add the assigned task trailer to each.

### Exit evidence

Record the independent repository root, actual branches and commit IDs, reviewed import inventory, ignored-file checks, verified upstream URL, commit, tree and Gitlink, and unchanged source repositories. Confirm that there are no fabricated tags, private project remotes or leaked artifacts. Resolve discrepancies before moving to foundation code.

## Work packages after repository activation

Complete P3-01 above first. Every package requires an isolated task, reviewed atomic commits, tests tied to the exact revision and an updated blocker record. Use synthetic fixtures. Stop affected work on boundary drift. The [feature map](feature-map.md), [register](integration-register.md) and [test cases](regression-matrix.md) define scope. These foundation tests cannot certify the later runtime cases.

| Task and prerequisites | Deliverable and reviewer | Acceptance evidence |
|---|---|---|
| P3-02 after 01 | Platform establishes module paths, composition manifest and isolated worktree rules. Record Go import constraints and Dashboard asset boundaries. | Verify pin before and after a clean composition dry run. Reject upstream writes, path escapes, cyclic imports, undeclared patch inputs and generated artifacts in Git. |
| P3-03 after 02 | Security defines typed configuration, dependency injection, cancellation, redacted logging and operator versus device identity context. | Synthetic invalid configuration, missing credentials, cross-team action, stale grant and log-capture tests fail safely. No global entitlement edits. |
| P3-04 after 03 | Fleet reviewer specifies I1–I7 adapter interfaces for startup, authorization, authoritative host resolution, provider targeting, activity, queries and transport. | Compile interfaces with fakes. Demonstrate dependency direction, deny ambiguous host identity, preserve native contracts and reject duplicate registration. Defer feature mounts. |
| P3-05 after 03–04 | DBA defines independent pools, migration namespaces, operation states, outbox, fencing, reconciliation and recovery manifest contracts. | Simulate partial failure, lost reply, duplicate reservation, delete race, below-floor gap and mismatched restore. Reject cross-owner writes. No real migration or data import. |
| P3-06 after 04–05 | Android, Dashboard and Gateway reviewers establish sanitized contract fixtures and test harnesses for v151, AMAPI, embedded navigation and fixed WS paths. | Check missing versus false fields, UUID correlation, native route precedence, origin and revocation contracts. Identify assumptions awaiting device trials. No APK changes. |
| P3-07 after 02–06 | QA consolidates baseline tests and dependency checks. Maintainer verifies imports, provenance and clean upstream state. | Publish reviewed task → commit → test manifest, unresolved exceptions, recovery instructions and Phase 4 wave proposal. Repeat checks from clean inputs. |

If a foundation check fails, stop promotion, preserve evidence and isolate the failing task for review. Keep the last reviewed foundation available. No legacy replay, feature extraction, production image build, deployment, remote publishing or CI/CD activation is part of these packages.

## Gate 3 review

Present foundation changes, integration boundaries, tests and open risks for owner review. Only after approval may an annotated `gate-3-approved` tag identify that exact existing revision. No release or production action follows automatically.
