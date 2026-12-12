# Physical patch ledger

Each row is a proposal. Join ID to [path, SHA-256, series and position](lineage.json), [hunks and symbols](source-evidence.json) and [full dispositions](patch-ledger.json). Numbers in the dependency column denote behavior prerequisites resolved within the input family. An earlier slot may be a test or correction target. These edges do not establish application order. The first feature names the lead reviewer in the [feature map](feature-map.md). See the [lineage review](lineage.md) for shared limits and [exceptions](../architecture/integration-register.md) for mixed decisions.

Official hits count complete before / after hunk text matches at the same path, then total hunks including absent paths. Confidence describes the proposed treatment. No row authorizes reuse.

| Input | Primary | Features | Depends on | Hits | Confidence | Evidence and rationale |
|---|---|---|---|---|---|---|
| P01 | LICENSE_REVIEW | L E H A M R U V D N X K P | — | 121/0/302 | high | Split provider, host persistence, worker, remote sessions and UI from tier mutations. Quarantine licensing changes. |
| P02 | EXTRACT | R | P01 | 0/0/5 | high | Isolate frame worker, coordinate transforms and typed session client. |
| P03 | REFACTOR | R U | P02 | 4/0/23 | medium | Separate viewer lifecycle and worker packaging from lazy route wiring. |
| P04 | KEEP | U R A K | P03 | 0/0/13 | medium | Retain only host action and router mounts. Move capability checks and APK client out. |
| P05 | BLOCKED | Z | P01 | 0/0/1 | high | Development proxy listener excluded. Reopen only on owner scope change. |
| P06 | EXTRACT | R | P01 | 0/0/8 | high | Preserve pre-upgrade token rejection and binary header parsing in gateway. |
| P07 | EXTRACT | R | P03 | 0/0/7 | high | Normalize numeric viewer host parameter before session lookup. |
| P08 | REFACTOR | R | P03, P06 | 0/0/5 | medium | Couple renewal eligibility and positive TTL to authoritative state. Surface failures in viewer. |
| P09 | REFACTOR | R | P08 | 0/0/13 | medium | Separate origin resolution from guarded session transition SQL. |
| P10 | EXTRACT | R | P09 | 0/0/10 | high | Test the actual gateway mux and control handler registration. |
| P11 | REFACTOR | Z | P03 | 1/0/1 | medium | Define platform ignores for orphan webpack chunks only after repository creation. |
| P12 | REFACTOR | R | P09, P10 | 0/0/17 | medium | Split placeholder handling, guarded start timestamp and reclaim logic. |
| P13 | REFACTOR | R | P12 | 0/0/7 | medium | Keep nullable revoked digests aligned with selection and expiry semantics. |
| P14 | EXTRACT | R | P13 | 0/0/2 | high | Move transition argument ordering and UUID predicate regression together. |
| P15 | REFACTOR | R | P14 | 0/0/20 | medium | Separate peer claims, metrics and terminal state polling from durable decisions. |
| P16 | EXTRACT | R K | P15 | 0/0/6 | high | Preserve stale connecting reclamation test. Drop incidental formatting from feature scope. |
| P17 | EXTRACT | R | P15 | 0/0/10 | high | Preserve single resume across viewer remounts. |
| P18 | EXTRACT | R | P12, P17 | 0/0/4 | high | Preserve placeholder sequence treatment across viewer and wire contract. |
| P19 | EXTRACT | R | P18 | 0/0/8 | high | Isolate zoom and wheel handling with coordinate tests. |
| P20 | EXTRACT | R | P19 | 1/0/30 | high | Keep keyboard translation, pointer gestures and worker lifecycle together. |
| P21 | BLOCKED | R | P20 | 0/0/17 | high | ACK UI and connection changes reversed by P22. Require new protocol evidence and owner approval to revive. |
| P22 | REFACTOR | R | P21 | 0/0/17 | medium | Retain reversal as negative regression. Test write safety separately without restoring ACK dependency. |
| P23 | REFACTOR | C V | P01 | 0/0/3 | medium | Separate signed handoff presentation from import and partial Pub/Sub enrollment fixtures. |
| P24 | REFACTOR | P V K | P01 | 0/0/4 | medium | Separate keyguard flag parsing from native AMAPI normalization. |
| P25 | EXTRACT | P V | P01 | 0/0/4 | high | Preserve Brave schema, package coexistence and actual device read-back tests. |
| P26 | REFACTOR | F P K C R U A D H V S | P20, P23, P24, P25 | 15/4/271 | medium | Split grants, file operations, touch control, kiosk ordering, signed config, profile and historical schema edits. |
| P27 | REFACTOR | F U | P26 | 0/0/3 | medium | Keep transfer queue and progress accounting separate from root template changes. |
| P28 | REFACTOR | F D | P26 | 0/0/1 | medium | Re-home file audit under custom journal. Timestamp precedes grants despite later patch position. |
| P29 | EXTRACT | F P H | P26 | 0/0/3 | high | Separate explorer state from stale or incomplete policy evidence rejection tests. |
| P30 | EXTRACT | K | P26 | 0/0/1 | high | Move kiosk feature layout with its policy component subject to visibility limits. |
| P31 | EXTRACT | F | P26 | 0/0/1 | high | Bind grant client to scoped endpoints and expiry. |
| P32 | REFACTOR | F P | P31 | 0/0/2 | medium | Separate cache limits tests from all-files settings command authorization. |
| P33 | REFACTOR | F D C | P27, P29, P31, P32 | 0/0/21 | medium | Split ZIP streaming, resume, history and metrics. Exclude generated SQL parser churn. MySQL change is final newline only. Preserve config UI export. |
| P34 | REFACTOR | U K N | P26 | 3/0/23 | medium | Centralize hidden action policy. Intermediate visibility superseded by P39 then P44. |
| P35 | EXTRACT | U K N D | P34 | 0/0/5 | high | Preserve visibility and custom migration assertions against independent schema. |
| P36 | LICENSE_REVIEW | L | P01 | 0/2/6 | high | Restoration of server and PremiumRoutes checks needs review across subsequent overrides. |
| P37 | LICENSE_REVIEW | L | P36 | 0/1/2 | high | Restored tier helpers match native predicates. Require independent entitlement review. |
| P38 | REFACTOR | D N | P01 | 0/0/1 | medium | Convert hostRefs deletion fixture into retention and orphan checks for dormant rows. |
| P39 | REFACTOR | A U K N | P34, P36, P37 | 4/0/24 | medium | Separate role-limited catalog route and back links from transient surface re-enablement. |
| P40 | REFACTOR | D | P38 | 2/0/2 | medium | Replace disposable DB environment switch with isolated schema fixtures and explicit target checks. |
| P41 | REFACTOR | A N | P39 | 0/0/15 | medium | Extract catalog search only. Quarantine notification preview and data. |
| P42 | LICENSE_REVIEW | L | P36 | 1/0/2 | high | Empty-key result conflicts with native license validation. Hold all entitlement changes. |
| P43 | EXTRACT | E | P01 | 0/0/2 | high | Preserve corrected QR admin receiver and matching enrollment test. |
| P44 | REFACTOR | U K N | P39 | 0/0/11 | medium | Retain final hidden actions with visible passcode status and existing recovery paths. |
| P45 | REFACTOR | E M U D | P01 | 8/0/61 | medium | Map unique assignment to custom identity and implement scoped list search before pagination. |
| P46 | REFACTOR | A P | P39 | 0/0/31 | medium | Reconcile host-only app actions with assignment supersession and durable command identity. |
| P47 | REFACTOR | H M R A | P01 | 0/0/19 | medium | Separate inventory delta acknowledgements from host writes and load fixtures. |
| P48 | EXTRACT | W F H | P47 | 0/0/8 | high | Keep authenticated wake hub and probes independent from durable commands. |
| P49 | REFACTOR | P V K | P24 | 1/0/6 | medium | Strict reset boolean validation needs provider-specific merge and policy tests. |
| P50 | REFACTOR | M P H U K | P45, P47, P49 | 13/0/52 | medium | Split reset evidence projection, unknown values and monitoring clock from global host query. |
| P51 | REFACTOR | S P U V | P26, P47 | 2/0/49 | medium | Separate whole-profile schedules and per-device exceptions from editor and native profile flows. |
| P52 | REFACTOR | X | P01 | 8/2/28 | medium | Resolve XML, SAML and WebSocket versions in target dependency graph. |
| P53 | REFACTOR | X U | P03 | 8/1/17 | medium | Target already pins Storybook 8.6.19. Reassess transitive resolutions separately. |
| P54 | REFACTOR | X | P52 | 25/0/29 | medium | Separate go-github API consumers and RPM reader replacement. Require metadata and signature parity. |
| P55 | REFACTOR | X | P54 | 2/0/5 | medium | Reassess ar dependency independently from bounded Debian archive parser and fixtures. |
| P56 | REFACTOR | X | P52 | 21/4/53 | medium | Native JOSE v4 imports overlap. Check crypto vectors and module resolution separately. |
| P57 | REFACTOR | X | P56 | 6/6/49 | medium | Recompute indirect Docker and system module requirements from target builds. |
| P58 | REFACTOR | X U | P53 | 55/1/58 | medium | Validate Node resolver against frontend aliases and webpack before changing lockfile. |
| P59 | REFACTOR | X V | P52 | 3/0/5 | medium | Reconcile discovery enums and reject unsupported role capabilities with matching SDK. |
| P60 | REFACTOR | X V | P59 | 1/0/1 | limited | Scope Google update masks to supported fields. Verify against chosen SDK and existing native policies. |
| A01 | LICENSE_REVIEW | L E H A M R U V D N X K P | — | 124/0/259 | medium | Split provider, host persistence, worker, remote sessions and UI from tier mutations. Quarantine licensing changes. |
| A04 | KEEP | U R A K | P03 | 0/0/13 | medium | Retain only host action and router mounts. Move capability checks and APK client out. |
| A26 | REFACTOR | F P K C R U A D H V S | P20, P23, P24, P25 | 20/4/270 | medium | Split grants, file operations, touch control, kiosk ordering, signed config, profile and historical schema edits. Port uses ProfileForm. |
| A34 | REFACTOR | U K N | A26 | 5/0/23 | medium | Centralize hidden action policy. Intermediate visibility superseded by P39 then P44. |
| A35 | EXTRACT | U K N D | A34 | 0/0/4 | medium | Preserve visibility and custom migration assertions against independent schema. |
| A38 | REFACTOR | D N | A01 | 0/0/1 | medium | Convert hostRefs deletion fixture into retention and orphan checks for dormant rows. |
| A39 | REFACTOR | A U K N | A34, P36, P37 | 5/0/24 | medium | Separate role-limited catalog route and back links from transient surface re-enablement. |
| A44 | REFACTOR | U K N | A39 | 0/0/11 | medium | Retain final hidden actions with visible passcode status and existing recovery paths. |
| A45 | REFACTOR | E M U D | A01 | 9/0/61 | medium | Map unique assignment to custom identity and implement scoped list search before pagination. |
| A50 | REFACTOR | M P H U K | A45, P47, P49 | 16/0/50 | medium | Split reset evidence projection, unknown values and monitoring clock from global host query. |
| A51 | REFACTOR | S P U V | A26, P47 | 4/0/35 | medium | Separate whole-profile schedules and per-device exceptions from editor and native profile flows. Port uses ProfileForm. |
| AF1 | BLOCKED | D | P28, A45 | 3/0/8 | limited | Historical prepare and Goose backfill unsafe without exact journal. DBA must prove matched transition and restore. |
| AF2 | EXTRACT | S V | A51 | 0/0/1 | medium | Adapt schedule fixtures for hidden and self-service fields. |
| AF3 | REFACTOR | M | A50 | 7/0/9 | medium | Separate DPC host_seen_times logic from native mobile status calculations. |
| AF4 | REFACTOR | V | A01 | 0/0/1 | medium | Correct test block boundary only where DPC extension tests join enum discovery. Revalidate after SDK selection. |
| AF5 | REPLACE | V | A01 | 0/0/1 | limited | Use native software orchestration seam instead of porting old batch call. Verify moved-host parity. |
| AF6 | EXTRACT | P V | A51 | 0/0/1 | medium | Rebind profile update test to target service signature. |
| B01 | LICENSE_REVIEW | L E H A M R U V D N X K P | — | 135/0/205 | medium | Split provider, host persistence, worker, remote sessions and UI from tier mutations. Quarantine licensing changes. Worker hunks omitted. Review F6 separately. |
| B04 | KEEP | U R A K | P03 | 0/0/13 | medium | Retain only host action and router mounts. Move capability checks and APK client out. |
| B26 | REFACTOR | F P K C R U A D H V S | P20, P23, P24, P25 | 27/5/270 | medium | Split grants, file operations, touch control, kiosk ordering, signed config, profile and historical schema edits. Port uses ProfileForm. |
| B34 | REFACTOR | U K N | B26 | 5/0/23 | medium | Centralize hidden action policy. Intermediate visibility superseded by P39 then P44. |
| B35 | EXTRACT | U K N D | B34 | 0/0/4 | medium | Preserve visibility and custom migration assertions against independent schema. |
| B38 | REFACTOR | D N | B01 | 0/0/1 | medium | Convert hostRefs deletion fixture into retention and orphan checks for dormant rows. |
| B39 | REFACTOR | A U K N | B34, P36, P37 | 6/0/24 | medium | Separate role-limited catalog route and back links from transient surface re-enablement. |
| B44 | REFACTOR | U K N | B39 | 0/0/11 | medium | Retain final hidden actions with visible passcode status and existing recovery paths. |
| B45 | REFACTOR | E M U D | B01 | 10/0/61 | medium | Map unique assignment to custom identity and implement scoped list search before pagination. |
| B50 | REFACTOR | M P H U K | B45, P47, P49 | 17/0/50 | medium | Split reset evidence projection, unknown values and monitoring clock from global host query. |
| B51 | REFACTOR | S P U V | B26, P47 | 10/0/36 | medium | Separate whole-profile schedules and per-device exceptions from editor and native profile flows. Port uses ProfileForm. |
| BF1 | BLOCKED | D | P28, B45 | 3/0/8 | limited | Historical prepare and Goose backfill unsafe without exact journal. DBA must prove matched transition and restore. |
| BF2 | EXTRACT | S V | B51 | 0/0/1 | medium | Adapt schedule fixtures for hidden and self-service fields. |
| BF3 | REFACTOR | M | B50 | 7/0/9 | medium | Separate DPC host_seen_times logic from native mobile status calculations. |
| BF4 | REFACTOR | V | B01 | 0/0/1 | medium | Correct test block boundary only where DPC extension tests join enum discovery. Revalidate after SDK selection. |
| BF5 | EXTRACT | P V | B51 | 0/0/1 | medium | Rebind profile update test to target service signature. |
| BF6 | REFACTOR | V A | B01 | 23/0/24 | medium | Isolate native Play install type and VPP selection from DPC catalog. Verify reconciliation and workers together. |
| BF7 | EXTRACT | H P V S | P47, B51 | 0/0/5 | medium | Adapt host software mocks, keyguard and schedule tests to current signatures. |
| BF8 | EXTRACT | R | P22 | 0/0/3 | medium | Preserve concurrent write regression independently of reverted input ACK UI. |
| C01 | LICENSE_REVIEW | L E H A M R U V D N X K P | — | 136/0/205 | medium | Split provider, host persistence, worker, remote sessions and UI from tier mutations. Quarantine licensing changes. Worker hunks omitted. Review F6 separately. |
| C04 | KEEP | U R A K | P03 | 0/0/13 | medium | Retain only host action and router mounts. Move capability checks and APK client out. |
| C26 | REFACTOR | F P K C R U A D H V S | P20, P23, P24, P25 | 27/5/270 | medium | Split grants, file operations, touch control, kiosk ordering, signed config, profile and historical schema edits. Port uses ProfileForm. |
| C34 | REFACTOR | U K N | C26 | 5/0/23 | medium | Centralize hidden action policy. Intermediate visibility superseded by P39 then P44. |
| C35 | EXTRACT | U K N D | C34 | 0/0/4 | medium | Preserve visibility and custom migration assertions against independent schema. |
| C38 | REFACTOR | D N | C01 | 0/0/1 | medium | Convert hostRefs deletion fixture into retention and orphan checks for dormant rows. |
| C39 | REFACTOR | A U K N | C34, P36, P37 | 6/0/24 | medium | Separate role-limited catalog route and back links from transient surface re-enablement. |
| C44 | REFACTOR | U K N | C39 | 0/0/11 | medium | Retain final hidden actions with visible passcode status and existing recovery paths. |
| C45 | REFACTOR | E M U D | C01 | 10/0/61 | medium | Map unique assignment to custom identity and implement scoped list search before pagination. |
| C50 | REFACTOR | M P H U K | C45, P47, P49 | 17/0/50 | medium | Split reset evidence projection, unknown values and monitoring clock from global host query. |
| C51 | REFACTOR | S P U V | C26, P47 | 10/0/36 | medium | Separate whole-profile schedules and per-device exceptions from editor and native profile flows. Port uses ProfileForm. |
| CF1 | BLOCKED | D | P28, C45 | 3/0/8 | limited | Historical prepare and Goose backfill unsafe without exact journal. DBA must prove matched transition and restore. |
| CF2 | EXTRACT | S V | C51 | 0/0/1 | medium | Adapt schedule fixtures for hidden and self-service fields. |
| CF3 | REFACTOR | M | C50 | 7/0/9 | medium | Separate DPC host_seen_times logic from native mobile status calculations. |
| CF4 | REFACTOR | V | C01 | 0/0/1 | medium | Correct test block boundary only where DPC extension tests join enum discovery. Revalidate after SDK selection. |
| CF5 | EXTRACT | P V | C51 | 0/0/1 | medium | Rebind profile update test to target service signature. |
| CF6 | REFACTOR | V A | C01 | 23/0/24 | medium | Isolate native Play install type and VPP selection from DPC catalog. Verify reconciliation and workers together. |
| CF7 | EXTRACT | H P V S | P47, C51 | 0/0/5 | medium | Adapt host software mocks, keyguard and schedule tests to current signatures. |
| CF8 | EXTRACT | R | P22 | 0/0/3 | medium | Preserve concurrent write regression independently of reverted input ACK UI. |
| C52 | REFACTOR | X | C01 | 28/0/28 | medium | Resolve XML, SAML and WebSocket versions in target dependency graph. |
| C53 | REFACTOR | X U | P03 | 11/0/11 | medium | Residual resolutions and lockfile updates after native Storybook overlap. Recompute target graph. |
| C54 | REFACTOR | X | C52 | 27/0/29 | medium | Separate go-github API consumers and RPM reader replacement. Require metadata and signature parity. |
| C55 | REFACTOR | X | C54 | 2/0/3 | medium | Parser and tests remain without original go.mod hunk. Verify dependency closure separately. |
| C56 | REFACTOR | X | C52 | 28/0/42 | medium | Only module graph edits remain. Native JOSE v4 source imports already present. Check dependency versions. |
| C57 | REFACTOR | X | C56 | 8/5/48 | medium | Recompute indirect Docker and system module requirements from target builds. |
| C58 | REFACTOR | X U | C53 | 55/0/58 | medium | Validate Node resolver against frontend aliases and webpack before changing lockfile. |
| C59 | REFACTOR | X V | C52 | 4/0/5 | medium | Reconcile discovery enums and reject unsupported role capabilities with matching SDK. |
| CF9 | REFACTOR | E U V | P43 | 2/0/3 | medium | Isolate MFA available_teams fixture from delayed enrollment rendering and native error assertions. |
