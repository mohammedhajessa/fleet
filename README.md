# Fleet Platform

Start with [operating rules](AGENTS.md), [current state](project-control/STATUS.md) and [decisions](project-control/DECISIONS.md). Gate 3 approved with validation conditions. Follow the [Phase 4 sequence](FLEET_PLATFORM_IMPLEMENTATION_PLAN.md#phase-4--incremental-feature-extraction) under D-044.

Use official Fleet v4.96.0 with embedded custom modules and Dashboard, an independent Remote Gateway and official MySQL and Redis. Preserve the stock entitlement checks. Android v151 remains reference evidence only.

## Foundation checks

Use Go 1.27.3, Git and Python 3.11+ on Linux. Initialize the official pinned submodule if starting from a fresh platform clone. Run the following from the repository root with a clean committed source tree.

```sh
(cd custom/backend && go test -count=1 ./... && go vet ./...)
python3 scripts/check-boundaries.py
python3 -m unittest discover -s tests -v
python3 scripts/compose.py
```

The last command checks the Gitlink and source state, stages the approved Go overlay in a disposable checkout, runs tests offline and checks the pin again. No Fleet process or containers start. For the separate experimental client see [Android build instructions](docs/android/build.md). See the [Phase 4 proposal](FLEET_PLATFORM_IMPLEMENTATION_PLAN.md#phase-4--incremental-feature-extraction) before considering extraction.

See [validation evidence](project-control/WORK_LOG.md) and [historical reviews](docs/archive/reviews.md).

## Full validation in disposable exports

Export the pinned commit with `git -C upstream/fleet archive HEAD` into an empty directory. For the integrated comparison run `python3 scripts/compose.py --validation-source "$OUT"` with an unused absolute path outside the repository. This adds a test-only startup check and closes its custom pool after verification. Never distribute that binary.

In each export use Node 24, Yarn Classic, Go 1.27.3 and a C compiler. Use the same version linker flags for both builds.

```sh
yarn install --frozen-lockfile --non-interactive
yarn generate:osquery-sql-parser
NODE_ENV=production yarn run webpack
go run -mod=readonly github.com/kevinburke/go-bindata/go-bindata -pkg=bindata -tags full -o=server/bindata/generated.go frontend/templates/ assets/... server/mail/templates
v=github.com/fleetdm/fleet/v4/server/version
CGO_ENABLED=1 go build -mod=readonly -trimpath -tags full,fts5,netgo \
  -ldflags "-s -w -X $v.appName=fleet -X $v.version=4.96.0 -X $v.revision=74050d0ebf40a13febb3b1a1d9273072a9a9a9a0 -X $v.goVersion=go1.27.3" ./cmd/fleet
go test -count=1 -mod=readonly ./server/goose
# Integrated export only
go test -race -count=1 -mod=readonly ./server/fleetcustom/...
```

Use a private network without published ports, empty MySQL 8.4 schemas and Redis 7.4. Separate runtime and migration users per schema. Run `fleet prepare db --no-prompt` twice on disposable fleet_core as core_ddl. For `fleet serve`, set Fleet MySQL and Redis addresses to mysql:3306 and redis:6379, use core_app on fleet_core and supply the fleet_custom custom_app password via FOUNDATION_TEST_PASSWORD. Use temporary credentials only. See [the recorded checks](project-control/WORK_LOG.md#isolated-foundation-validation) for assertions and limits.

### Ubuntu WSL integration control

`tests/integration/compose.yaml` uses the `fleet-platform-integration` project, private networks, project-owned volumes and Fleet on `127.0.0.1:19184`. The Gateway profile requires a compatible Gateway image and Fleet transport; the native licensing control runs without it. Use verified local images and synthetic data only.

```sh
lab="$HOME/.local/state/fleet-integration"
python3 tests/integration/init.py "$lab" --fleet-image "$verified_fleet_image" --dpc-apk "$apk"
python3 tests/integration/prepare.py "$lab"
docker --context default compose --env-file "$lab/.env" -f tests/integration/compose.yaml up -d fleet
python3 tests/integration/native_tl.py free --admin-password-file "$lab/admin.pass"
```

When reusing this lab, retain its private seed and credentials with its volumes. Run the control with a stock or candidate executable bound to its source revision. The loopback HTTP configuration is for the native lab cases; physical-device validation needs a trusted HTTPS fixture. Compose shutdown without `-v` preserves the test data.

For the P4-03 candidate, run from a private validation snapshot with the verified v152 APK
and the retained Gate 3 Dashboard dependency export. `candidate.py` checks the pinned Yarn
lockfile and rebuilds the Dashboard and its local QR module before embedding them. Use the
existing initialized lab, including its private `admin.pass`. Run the cases sequentially
because they share one Compose project.

```sh
python3 tests/integration/candidate.py "$candidate" --apk "$apk" \
  --fleet-source "$pinned_fleet_checkout" --dashboard "$dashboard_export"
python3 tests/integration/run_p403.py "$candidate" --lab "$lab" --apk "$apk"
python3 tests/integration/run_p403.py "$candidate" --lab "$lab" --apk "$apk" --dev-license
```

The second run uses Fleet's built-in development license and the synthetic `Fixture A` and
`Fixture B` fleets, enrollment secrets and matching team-user fixtures from the native controls.
The runner registers synthetic devices, deletes one through Fleet, and verifies that the new
enrollment uses a new host and credential. Its output is partial P4-03 evidence.

For Dashboard enrollment, use Fleet's built-in TLS listener and set Fleet's **Server URL**
to its device-reachable HTTPS address. DPC publishes that address, not the current
browser origin or an environment override. Mount the TLS files read-only from private storage.
Settings → Integrations → MDM → Fleet DPC enrollment settings displays the active address,
APK digest, and download. Hosts → Add hosts → Android offers personal and company-owned Fleet
DPC enrollment without a Google connection. Users enter a unique Employee ID (Assignment-To)
before provisioning. The separate Google Android Enterprise connection uses Fleet's server
private key; keep `LAB_SERVER_PRIVATE_KEY` stable in the private lab environment file.
`tests/integration/dpc_dashboard.cjs` runs the navigation and provisioning cases in Edge
against the loopback HTTPS fixture (arguments: Edge executable, private password file,
certificate, and HTTPS origin). A physical device requires its own trusted HTTPS endpoint.

## Detached validation jobs

Start long builds and tests from a separate WSL shell outside the writer lease. Use disposable copies of the exact reviewed inputs on the Linux filesystem. Tests that inspect Git history need a local checkout with the relevant platform commits and pinned upstream objects. A source-only archive suffices for commands that do not inspect Git. Record the task, source revision or snapshot hash, upstream pin, command, tool or image identity and fixture IDs in the work log or job metadata. Only sanitized results belong in Git.

The example uses a Go check. Set `source_dir` to the disposable export and replace the example command with the approved check and pinned toolchain.

```bash
umask 077
jobs="$HOME/.local/state/fleet-jobs"
mkdir -p -m 700 -- "$jobs"
test "$(stat -Lc '%u:%a' "$jobs")" = "$(id -u):700" || exit 1
job=$(mktemp -d "$jobs/job.XXXXXXXX") || exit 1
tmux -S "$job/tmux.sock" new-session -d -s check -c "$source_dir" \
  /usr/bin/bash -c '
    umask 077
    dir=$1
    shift
    "$@" >"$dir/output.log" 2>&1
    result=$?
    printf "%s\n" "$result" >"$dir/result.tmp" &&
      mv -- "$dir/result.tmp" "$dir/result" || exit 125
    exit "$result"
  ' _ "$job" go test -count=1 ./...
printf '%s\n' "$job"
```

Check `tmux -S "$job/tmux.sock" has-session -t check`, the private log and the final `result`. Verify expected artifacts and their hashes. A live session can be reattached. A missing result with an absent session means the outcome is unknown. Check for remaining children or test resources before retrying from the last verified input. Use a new job directory for a retry. WSL shutdown terminates the job, while files written to disk remain available subject to normal host recovery.
