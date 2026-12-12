# Feature and module map

Read each requirement in both directions. Each feature letter maps to test T plus that letter in the [acceptance matrix](../testing/regression-matrix.md). Hook IDs refer to the [register](../architecture/integration-register.md). The [ledger](patch-ledger.json) splits shared inputs by feature. Owners are proposed review roles. Paths follow the [proposed layout](../architecture/target-repository-structure.md). Bare module names live under `custom/backend/modules/`, adapters under `custom/backend/`, Dashboard and services under `custom/`. Waves indicate earliest extraction sequence after Gate 3. Zero denotes prerequisites.

| ID | Requirement | Reviewer | Target | Integration | Wave | Physical inputs |
|---|---|---|---|---|---|---|
| E | Enrollment, assignment and deletion | Identity | android + adapters/identity | I1 I2 I3 I4 | 1 | P01, P43, P45, A01, A45, B01, B45, C01, C45, CF9 |
| H | Heartbeat, commands, inventory and results | Android | android | I1 I2 I3 I4 I5 | 2 | P01, P26, P29, P47, P48, P50, A01, A26, A50, B01, B26, B50, BF7, C01, C26, C50, CF7 |
| A | APK catalog, assignments and package controls | Apps | apk-management + dashboard | I1 I2 I5 I6 | 3 | P01, P04, P26, P39, P41, P46, P47, A01, A04, A26, A39, B01, B04, B26, B39, BF6, C01, C04, C26, C39, CF6 |
| M | Host list, monitoring and reset evidence | Hosts | monitoring + dashboard | I2 I3 I5 I6 | 2 | P01, P45, P47, P50, A01, A45, A50, AF3, B01, B45, B50, BF3, C01, C45, C50, CF3 |
| R | Remote screen, control and capture restrictions | Transport | remote + services/remote-gateway + dashboard | I1 I2 I7 I6 | 4 | P01, P02, P03, P04, P06, P07, P08, P09, P10, P12, P13, P14, P15, P16, P17, P18, P19, P20, P21, P22, P26, P47, A01, A04, A26, B01, B04, B26, BF8, C01, C04, C26, CF8 |
| U | Embedded routes, actions and shared assets | Dashboard | dashboard | I2 I6 | 1 | P01, P03, P04, P26, P27, P34, P35, P39, P44, P45, P50, P51, P53, P58, A01, A04, A26, A34, A35, A39, A44, A45, A50, A51, B01, B04, B26, B34, B35, B39, B44, B45, B50, B51, C01, C04, C26, C34, C35, C39, C44, C45, C50, C51, C53, C58, CF9 |
| V | AMAPI, Play and native compatibility | Fleet | adapters/fleet + native Fleet | I2 I4 I5 | 0 | P01, P23, P24, P25, P26, P49, P51, P59, P60, A01, A26, A51, AF2, AF4, AF5, AF6, B01, B26, B51, BF2, BF4, BF5, BF6, BF7, C01, C26, C51, CF2, CF4, CF5, CF6, CF7, C59, CF9 |
| D | Migration, journals and recovery | DBA | custom schema migrator + recovery tooling | I3 I8 | 0 | P01, P26, P28, P33, P35, P38, P40, P45, A01, A26, A35, A38, A45, AF1, B01, B26, B35, B38, B45, BF1, C01, C26, C35, C38, C45, CF1 |
| N | Dormant notification records | Data owner | restricted retention only | I3 I8 | hold | P01, P34, P35, P38, P39, P41, P44, A01, A34, A35, A38, A39, A44, B01, B34, B35, B38, B39, B44, C01, C34, C35, C38, C39, C44 |
| X | Dependency and toolchain compatibility | Security | build and upstream review | I9 | 0 | P01, P52, P53, P54, P55, P56, P57, P58, P59, P60, A01, B01, C01, C52, C53, C54, C55, C56, C57, C58, C59 |
| L | Native entitlements | Licensing | unchanged Fleet | IL | hold | P01, P36, P37, P42, A01, B01, C01 |
| K | Kiosk and passcode restrictions | Policy | policies + dashboard | I2 I4 I6 | 3 | P01, P04, P16, P24, P26, P30, P34, P35, P39, P44, P49, P50, A01, A04, A26, A34, A35, A39, A44, A50, B01, B04, B26, B34, B35, B39, B44, B50, C01, C04, C26, C34, C35, C39, C44, C50 |
| P | Profile, browser, keyguard and reset policies | Policy | policies | I2 I4 | 3 | P01, P24, P25, P26, P29, P32, P46, P49, P50, P51, A01, A26, A50, A51, AF6, B01, B26, B50, B51, BF5, BF7, C01, C26, C50, C51, CF5, CF7 |
| C | Signed configuration handoff | Security | android + dashboard | I1 I2 I6 | 3 | P23, P26, P33, A26, B26, C26 |
| F | File grants, requests and transfer | Files | file-management + services/remote-gateway + dashboard | I1 I2 I6 I7 | 4 | P26, P27, P28, P29, P31, P32, P33, P48, A26, B26, C26 |
| W | Wake and degraded polling | Transport | android + services/remote-gateway | I1 I2 I7 | 2 | P48 |
| S | Schedules and device exceptions | Policy | policies + dashboard | I2 I4 I6 | 3 | P26, P51, A26, A51, AF2, B26, B51, BF2, BF7, C26, C51, CF2, CF7 |
| Z | Development infrastructure | Platform | future local build rules only | I9 | hold | P05, P11 |

## Extraction order after separate implementation approval

1. **Prerequisites (wave 0).** Establish clean native V/X fixtures, TL controls and D ownership. Prove historical import and recovery independently of empty installs before accepting live state. Freeze synthetic API fixtures and retention rules. Resolve IL before sharing mixed code.
2. **Wave 1.** Build E and the minimal U entry point. Prove one provider mapping, team isolation, lost-response recovery and deletion fencing. No dependent operation may trust an unresolved mapping.
3. **Wave 2.** Persist H and M before enabling W hints. Prove replay-safe results, partial inventory, stale evidence and sustained degraded polling. Reject a design that needs a live socket for correctness.
4. **Wave 3.** A and C depend on identity, authorization, immutable artifacts or verified signing context and durable commands. P precedes S and K. Prove native separation and recovery. Keep hidden actions under B-008.
5. **Wave 4.** R requires scoped leases and the same-origin transport proven by W. F adds grants, audit, queued metadata and bounded streaming. Complete each Dashboard slice with its API and denial cases. Run combined outage and restore tests before cutover.

Keep N inactive. Z excludes the proxy and permits future ignore rules only. L remains native. For every wave, record test results against exact revisions, inspect remaining dependencies and require a separate retirement decision. No bulk deletion.

## Coverage beyond patch subjects

The [historical feature inventory](../archive/custom-feature-inventory.md) also depends on the external APK (E/H/P/S/R/F/W/C), Git provenance and build scripts (X/Z), Compose and Gateway contracts (W/R/F), and offline artifact transfer and recovery procedures (A/D). These are separate evidence sources. The 23 historical manifest labels roll up into the 18 rows above. Screen capture belongs to R, browser settings to P, passcode to K, both schedule and exception labels to S, assignment to E/M, shared authentication to I2 and build or operational infrastructure to X/Z/D. The [dependency review](../architecture/dependencies.md) records persistence, UI and device conditions.
