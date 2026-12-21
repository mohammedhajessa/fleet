# Regression and acceptance matrix

All cases are planned. Use the same clean v4.96.0 and candidate fixtures for native comparisons. Join each row to all inputs in the [feature map](../patches/feature-map.md) and their historical test files and changed test declarations in [the ledger](../patches/patch-ledger.json) and [evidence](../patches/source-evidence.json). Empty test lists mean the input itself supplies no test path. Require a dedicated case even when historical tests exist.

| Test | Fixture, stimulus and required observation |
|---|---|
| TE | Race duplicate bootstrap/enroll and deletion across token reservation, host creation and lost response. One live mapping and recoverable credential, revoked device denied after delete. Verify QR download digest. |
| TH | Drop response after commit, repeat command UUID with mixed file results and omit baseline sections. One terminal effect, accepted sections retained, mismatches request full inventory. |
| TA | Use global admin and maintainer, denied team and observer catalog writes, wrong-device download, interrupted resume and superseded host action. Exact digest and one intended package state, no Library call. |
| TM | Compare list, detail and count across two teams and page boundaries. Refresh clock offline, restore fresh heartbeat. Unknown differs from false, no stale success or unauthorized count. |
| TR | Exercise start, placeholder, rotation, input, denied capture, stop and reconnect during concurrent writes. One active slot, ordered frames, no stale token access, leaked peers or ACK prerequisite. |
| TU | Cold load prefixed deep links, expired session and stale chunk then retry. Verify SPA and native MFA, role menus, no duplicate mounts or denied API success. |
| TV | Deliver duplicate Pub/Sub and partial imports beside DPC, change team and Play install mode. One correct native assignment and policy, no cross-provider writes, default and zero-touch flows preserved. |
| TD | Test empty, gap, changed digest and orphan snapshots. Fail mid-DDL and restore. Reject ambiguous states, prove matched rows, identities, journal sets and artifact hashes before reopening. |
| TN | Restore legacy rows and delete host. Verify approved retention or quarantine, zero active surfaces, processing or unintended cascades. |
| TX | Compare pinned and proposed module graphs, frozen frontend resolution, lint aliases, SAML, JOSE vectors, RPM and deb metadata. Reject invalid archives and policy expansions. Require reviewed dependency and advisory delta. |
| TL | Compare missing, invalid, expired and authorized keys against clean Fleet. Assert matching server, direct route and UI decisions for every tier and role. |
| TK | Test existing kiosk recovery and passcode status with stale capability evidence and denied operator. No new start or passcode action surfaced. Verify recovery after offline retry. |
| TP | Exercise Brave coexistence, keyguard flags, strict reset booleans and conflicting settings. Reject invalid profiles. Require current DPM read-back before verified state after retry. |
| TC | Verify authorized settings and target proof with experimental fixtures. Reject tampered or stale envelopes. Interrupted handoff preserves prior identity and server until confirmed. |
| TF | Expire grant during transfer, duplicate request ID, interrupt ZIP and resume ranges. Verify hash, offset, cache isolation, bounded queue, audit and zero post-revocation bytes. |
| TW | Disconnect all 600 clients, rotate leases and reconnect together. Durable queue drains without lost accepted commands, unbounded growth or cross-device delivery. |
| TS | Exercise overlapping boundaries, expiry, offline fallback, stale nonce and per-device exception. One valid whole profile per state, consistent checksum and deterministic recovery. |
| TZ | Inspect tracked files and runtime inventory. No proxy service or generated chunks tracked. Verify platform ignore rules after activation. |

## Mandatory variants and evidence

For each Phase 4 slice, inventory the historical controls and workflows from the
selected source, patches, and client contract before changing the Dashboard.
Compare the running candidate's navigation, fields, actions, results and
negative cases with that inventory. Record scope exclusions explicitly and
carry them to the owning slice. A substitute control or a source-only
comparison does not establish historical parity.

For every applicable row, run a permitted case and a denied case with a wrong team, expired credential, disallowed tier or invalid input. Repeat after timeout, concurrent duplicate and injected failure, then recover with and without process restart. Expect no unauthorized disclosure or state change, no extra committed effect and a consistent result or explicit quarantine. For read-only views require stable scope and ordering. For tooling repeat from clean inputs and reject drift. Record response status, normalized payload, state delta, audit correlation and resource cleanup. Redact secrets and personal data.

Use Go unit, race and integration fixtures, frontend component and asset tests, MySQL recovery snapshots and physical v151 trials as appropriate. Reuse assertions such as P14 TestTransitionBindsTheSessionUUIDIntoTheWhereClause, P16 TestReconcileReclaimsAStaleConnectingSession, P25 TestBrowserAppEvidenceRequiresActualDPMReadback, P29 TestFourPolicyReadbackContract and P50 TestAndroidMonitoringHostDataPreservesUnknownAndFalse. Compare with native TestReconcileAndroidApps and TestBatchAndroidApps. Report fixture provenance, commit/tree, environment, expected versus actual outcome and reviewer. Require every applicable assertion to pass. Document historical results separately from new runs.

Missing fixtures include a sanitized representative journal and matched backup, authorized role and license combinations, real signed-device exchanges across supported OEMs and management modes, and a reference workload. Data owner sets retention and recovery objectives. Security approves lease and revocation limits. Platform owner approves latency, error, resource and drain thresholds before tests. Unset thresholds block acceptance.

The P4-04 mixed-traffic fixture is `tests/dpc_mixed_workload_test.go`. In a disposable, pinned Fleet export, compile it beside the Android signature tests and run `TestMixedDPCWorkload` with `FIXTURE_DPC_MIXED_INPUT` pointing to a private fixture manifest. The manifest supplies a trusted CA file, a disposable Fleet operator token, and distinct synthetic host IDs, UUIDs and PKCS#8 keys. The fixture accepts only `https://localhost:19198`; the runner responds to its `stop_gateway` and `start_gateway` phase markers after stopping or starting the disposable private Gateway. The smoke profile uses 3–8 identities and accelerated timing. With `restart_services: true`, it instead emits `DPC_MIXED_RESTART <service> <command UUID>` for Fleet, MySQL and Redis. The runner must verify the command is pending on both sides of each separate restart and confirm with `<service>_restarted`. That case requires persistence across container stop/start for MySQL and Redis. The capacity profile requires the recorded approval reference, 50/200/600 identities, 30–120 minutes of steady work and an `apps_per_device` inventory size. It uses the DPC's 0–60 s startup spread, 60–72 s periodic reporting and 15-minute full reconciliation. It records per-path status, latency and body bytes for full inventory, changed and unchanged inventory deltas, and management traffic. Collect infrastructure counters independently and agree representative inventory and workload limits before treating a capacity run as evidence. Remote support and file transfer quality remain in their own gated tests.

## Extraction fixture inventory

| Scope | Available baseline | Acceptance still required |
|---|---|---|
| TL / TX | v4.96.0 74050d0; D-041 HTTP controls and frozen Dashboard build; ledger holds A01/B01/C01/P01/P36/P37/P42 | Licensing and Security reviewers: authorized tier/role fixtures, native route/UI comparison, advisory and vector review. B-003 port claims excluded. |
| TV / TE | Pinned native host SELECT on synthetic rows and Go adapter collision checks; experimental 152 and reference 151 | Fleet and Identity reviewers: MySQL/provider and Play exchanges, approved device pair and lab scope. The native UUID preference is not identity authority. |
| TD / TN | Disposable SQL only | DBA and data owner: representative matched cut, retention, recovery limits and archive disposition. |
| TW / TH / TR / TF | Source estimate below | Platform and Security owners: workload revision, p95/p99, errors, resource ceilings, drain time, lease and revocation limits. |

Review roles are not named approvals. Owner must supply named reviewers, fixture revisions and thresholds before accepting affected cases.

### TL integration comparison

Use the dedicated test VM and synthetic principals and records. Compare the authorized historical image, stock v4.96.0 and the candidate with the approved four services. Record exact source trees, immutable image digests, fixture revision, and separate observations from Dashboard navigation, direct API calls and backend state or authorization decisions.

| Case | Required observation |
|---|---|
| Missing key | Measure tier plus actual fleet/team list, policy and software actions. Candidate follows stock Free. Record any licensed historical difference under B-007. |
| Invalid or unsigned key | Confirm startup rejects the key and no Dashboard or API becomes reachable. Do not change the clock or substitute a signing key. |
| Expired signed key | Compare startup, license-expiration header and Dashboard state, then record direct operation results and data effects. |
| Valid authorized license | Compare signed tiers from authorized fixtures using global admin, team maintainer, observer, wrong-team and unauthenticated actors. Check dashboard deep links, scoped fleet/team list, profile and Library reads/writes, and database state after denial. |
| Independent custom access | Under each runnable tier, confirm approved DPC actions work for the correct actor/device and fail for wrong-team, expired session or revoked device. Test the API and effect as well as the Dashboard. Keep unimplemented actions explicit. |

## TW and TH load gate

`HeartbeatService.kt:104,145–154,333–341` in the [client analysis](../android/dpc-v151-compatibility.md) indicates persistent 5–6 second successful idle polling during unhealthy wake. **600 / 6 to 600 / 5 gives 100–120 requests/s**, a source estimate only. A slower server interval cannot guarantee bounded fallback. Preserve durable work and prioritize results under pressure. Require bounded connection pools, queues, payloads, per-device concurrency and retry budgets, with observable overload and no acknowledgment before commit.

Follow the [outage protocol](test-strategy.md#widespread-wake-outage-acceptance). Compare healthy 600-device operation with total wake loss for at least two inventory periods at both rates, synchronized recovery, an HTTPS failure window and concurrent full inventory, commands, sessions and file work. Measure interarrival, p95/p99 latency, errors, CPU, memory, DB wait/locks, backlog, reconnect peaks, drain and physical-device battery separately. No lost accepted work, duplicate effects or unbounded queue growth. Do not equate synthetic traffic with device observations.
