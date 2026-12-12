# Fleet Platform

Start with [operating rules](AGENTS.md), [current state](project-control/STATUS.md) and [decisions](project-control/DECISIONS.md). Gate 3 approved with validation conditions. The continuity protocol requires owner acceptance before Phase 4. The [classification](docs/archive/reviews.md#classification-results) and [foundation plan](docs/archive/reviews.md#foundation-mandate) remain the implementation boundaries.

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
