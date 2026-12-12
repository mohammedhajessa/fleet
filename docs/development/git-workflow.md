# Git workflow

D-035 activates this policy exclusively here. Use main for approved revisions, develop for integration and temporary feature/* branches for isolated work. Phase 3 uses feature/platform-foundation. Use atomic Conventional Commits with a Task trailer. Record exact tests, reviewers, risks and results. Require review before merge and explicit owner approval for each gate. Annotate only approved implementation milestones on actual commits. Never backfill historical tags. Version platform releases independently and include source, tests, artifact hashes and upstream pin in manifests.

No project remotes, pushes, CI/CD or production credentials. Keep secrets, keys, employee data, backups, build outputs and APKs out of Git. Store local APKs under artifacts/ and track their sanitized manifests. Review staged paths and content. Keep the official Fleet Gitlink immutable. Compose only in isolated disposable directories. Never change historical repositories.

## Writer lock and handoff

Use WSL for Git, builds, tests and writer coordination. Start at the `fleet-platform/` Git root. Before writing, use `git --no-optional-locks status --porcelain=v2 --branch`, `git diff`, `git diff --cached` and `git ls-tree HEAD upstream/fleet`. Inspect the checked-out upstream revision too. Review file paths before opening diffs that may contain sensitive material.

Reserve one writer for the entire repository. In a separate WSL terminal, replace `<agent-command>` with the approved launch command and arguments. Interactive launches inherit the lock for their lifetime. For direct shell edits, open a shell under the lock and perform the authorized edits there.

```bash
umask 077
lock_dir="$HOME/.local/state/fleet-locks"
mkdir -p -m 700 -- "$lock_dir"
test "$(stat -Lc '%u:%a' "$lock_dir")" = "$(id -u):700" || exit 1
common_dir=$(git rev-parse --path-format=absolute --git-common-dir) || exit 1
lock_id=$(stat -Lc '%d-%i' "$common_dir") || exit 1
flock -n -E 75 "$lock_dir/$lock_id.lock" <agent-command>
```

Exit 75 from lock contention means another writer owns the slot. Leave the lock file in place, confirm who owns the session and wait. The kernel releases the lock when its last holding descriptor closes. The lock coordinates clients that follow this procedure in the same WSL distro and account. Before taking over, confirm old clients and children have stopped. An editor or native Windows process launched outside the procedure can still write. Background jobs use an isolated source export and start from a separate shell, so they neither mutate the checkout nor inherit its lock.

For Codex use the project's approved sandbox and human approval policy. For OpenCode verify its effective permissions, use `--standalone` for the pilot and invoke approved Linux commands via `wsl.exe --distribution <distro> --cd <absolute-linux-path> --exec <command>` when launched on Windows. Verify the distro, Git directory identity and HEAD. The current OpenCode executable is Windows-native. Until the two-way pilot verifies write isolation and teardown, use it for disposable fixtures under explicit supervision. Keep production credentials and privileged execution out of agent contexts. Tool grants and the lock do not replace owner authorization.

Leave dirty files and the index in place and reconcile `HEAD`, staged and unstaged diffs and untracked paths before transfer. Use explicit path staging. If additional recovery is required and authorized, capture reviewed staged and unstaged binary diffs separately against the recorded base and copy an explicit allowlist of untracked files to private Linux storage. Verify restoration in a disposable copy using `git apply --index` for the staged patch first, then `git apply` for the unstaged patch. Preserve staged or intent-to-add metadata in place when it falls beyond this patch method. Exclude secrets, ignored data and private artifacts. Never use a vendor undo, stash or reset as the default handoff.

### Two-way client pilot

Use a disposable repository on the shared mount with copies of the operating rules, synthetic decisions and one staged edit, one unstaged edit and one untracked file. Start a fresh Codex session, record the checkpoint and hand off to a fresh OpenCode session in the same fixture. Have OpenCode report the root, HEAD, task, dirty states, detached job receipt and exact next action. Give it one approved fixture edit in `handoff.txt` and verify that it preserves all pre-existing staged content. The operator adds the first client’s sanitized checkpoint to the fixture work log. Release the writer role and repeat from OpenCode to Codex with a second approved fixture edit. Compare the two handoffs with Git and recorded results. In each client, test a denied fixture action and confirm its marker was never created. The operator launches the existing authenticated clients, verifies active permissions and keeps approvals scoped to the fixture. Use synthetic data throughout and start Phase 4 only after owner review.
