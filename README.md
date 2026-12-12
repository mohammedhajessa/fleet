# Fleet Platform

Start with [operating rules](AGENTS.md), [current state](project-control/STATUS.md) and [decisions](project-control/DECISIONS.md). Gate 2 approved. D-035 and D-036 override imported historical guidance. The [classification](docs/archive/reviews.md#classification-results) and [foundation plan](docs/archive/reviews.md#foundation-mandate) remain the implementation boundaries.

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
