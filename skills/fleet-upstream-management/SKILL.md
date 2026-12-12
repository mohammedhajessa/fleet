---
name: fleet-upstream-management
description: Safely inspect, pin, compare, and update the official Fleet Git submodule without editing upstream source.
---
# Fleet Upstream Management

Use for Fleet source inspection, release discovery, submodule updates, and official change analysis.

1. Read `AGENTS.md`, the implementation plan, and project-control files.
2. Inspect `git status`, `.gitmodules`, the submodule Gitlink, current commit, tags, and version metadata.
3. Verify the official repository URL and pinned commit from repository evidence.
4. Keep official source immutable; put custom code outside the submodule.
5. For release comparisons, record versions, commits, tree hashes, release notes, and relevant API/schema/auth changes.
6. `check` must not move the submodule pointer or alter the working tree.
7. Move the pointer only during an approved `prepare`.
8. Record source provenance in the release manifest.
9. Stop if source identity or integrity is ambiguous.

**Output:** current/target Fleet revisions, changed subsystems, compatibility concerns, affected patches, and unresolved questions.

**Never:** edit `upstream/fleet`, use a floating production branch, or replace source without verification.
