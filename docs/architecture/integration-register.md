# Fleet integration and licensing register

Proposed decisions use the [official line references](fleet-integration-points.md) and [per-input evidence](../patches/source-evidence.json). I1–I9 and IL below describe the smallest review boundaries. Register a patch only if the corresponding adapter cannot meet the test independently. Owners can remove a hook once the stated alternative passes the same tests.

| ID | Evidence and gap | Minimum boundary, reviewer, risk and removal test |
|---|---|---|
| I1 | 01/26 families. `cmd/fleet/serve.go:189,905–906` runServeCmd and `server/service/handler.go:141,236` MakeHandler have no DPC registrar. | KEEP proposed startup and route calls only. Platform owns lifecycle, readiness and cancellation. High route precedence risk. Retire on supported registration passing TE/TH/TU. |
| I2 | P39/P45. `server/service/endpoint_utils.go:135–175`, middleware/auth/auth.go:38–84 and authz/authz.go:94–156 cover operator identity, without custom grants. | REPLACE duplicated session logic with Fleet handler context. Security adapter resolves role, host, team and action for every call. Avoid global policy edits. Retire wrapper on native action support passing TA/TF. |
| I3 | P01/P38/P45. `server/service/hosts.go:621,1237` DeleteHosts/DeleteHost, mysql/hosts.go:705,4358 and mysql/android.go:41 NewAndroidHost. Native Android creation assumes provider state. | Identity owns narrow core ensure/resolve facade. Conditional post-commit deletion hint only. High race risk. Keep primary reconciliation until authoritative lifecycle and unique provider mapping pass TE/TD including automated deletion. |
| I4 | P24/P26/P49/P51. `server/mdm/android/service/profiles.go:24,128` ReconcileProfiles, pubsub.go:44 and server/fleet/android.go:93. Native policy cannot represent DPC schedules. | Policy adapter consumes authorized targets. Separate custom validation, no AMAPI payload extensions. Retire targeting adapter if native APIs pass TV/TP/TS without cross-delivery. |
| I5 | P45/P50, AF3, AF5, BF6/CF6. `server/service/hosts.go:420` ListHosts, mysql/hosts.go:1227, service/activities.go:50 NewActivity, mysql/vpp.go:3125, android/service/app_reconciler.go:35–49. | Hosts reviewer uses scoped projection before sort/count/page, typed activity calls and native Play reconciliation. Conditional query hook only if stable scope cannot be obtained. Retire on native projection parity TM/TV. |
| I6 | P03, 04/39 families, CF9. `frontend/router/index.tsx:96,166–226` lazyPage, HostDetailsPage.tsx:289, frontend/services/index.ts:58, server/service/frontend.go:32 ServeFrontend. No DPC route. | KEEP route and action mounts only. Dashboard owns lazy pages and embedded templates. Upgrade risk from chunks and changed forms. Retire on supported extension slots passing TU/TA/TR. |
| I7 | P06/P10/P15/P26/P48. `server/service/handler.go:1337–1350` raw WS precedent cannot supply DPC session leases. | Transport owns fixed path bindings through I1 to private Gateway. High upgrade and disconnect risk. Remove binding only with compatible same-origin service passing TW/TR/TF. |
| I8 | AF1/BF1/CF1 vs `server/goose/up.go:54–84`. Official ordering does not validate historical drift. | DBA owns external preflight. No Fleet runner patch. Keep until exact journal and restore checks TD are native. |
| I9 | P52–60, C52–59. go.mod, package.json:147,175,190 and SDK call sites. | Security owns reviewed build graph. No blanket pin replacement. Retire exceptions after clean frozen resolution and TX/TV. |
| IL | 01/36/37/42. See holds below. | Licensing reviewer retains native checks without any integration patch. TL must match clean Fleet. |

## Mixed changes and upstream coverage

- **UPSTREAM** for Storybook 8.6.19 at package.json:175 and JOSE v4 imports at `server/mdm/apple/psso/pssocrypto/pssocrypto.go:41–42`. TX must cover crypto vectors and frontend build. Native serialize-javascript resolution at line 190 is 7.1.4 versus P53's 7.1.3. Never downgrade by transplant. C53/C56 still change lock or module graphs. No entire input qualifies for UPSTREAM.
- **REPLACE** AF5's obsolete batch invocation with native scope reconciliation through I5. `server/worker/software_worker_test.go:125` explicitly tests skipped deprecated Android tasks. Verify moved-host behavior in TV. BF6/CF6 self-service and forced selection remain parity questions.
- Review P52/C52 dependencies before P54–57. Revalidate go-github consumers, RPM and Debian parsing independently. P57 removes an indirect Docker requirement still present in official go.mod. P58/C58 alter ESLint resolution. P59/C59 guard role capabilities, while P60 changes Google field-mask selection at `server/mdm/android/service/androidmgmt/google_client.go:163–175`. Pair discovery and mask tests against one SDK. CF4's test brace only belongs to a combined historical source.
- Split 01 into I1/I6 call sites, custom persistence and provider adapters, separate Gateway, retained dormant data and held entitlement edits. For 26 keep file/config contracts separate from kiosk policy, SQL, touch UI and native tests. P27's template is a build concern. P33's MySQL edit only adds a newline. Generated parser output requires reproducible generation, no feature port.

## Licensing review register

Patch line numbers below identify diff section starts. **B-007 stays open.** Owner and independent licensing reviewer must record rights, allowed scope and TL results before any entitlement-sensitive reuse. No change to native licensing is proposed.

| Inputs | Verified effect and handling |
|---|---|
| P01/A01/B01/C01 | Licensing sections start at 465/465/444/444, PremiumRoutes at 6334/6305/6260/6260, permissions at 7669/7641/7598/7598 and app.go at 11959/10807/10764/10764. Isolate all tier changes. Only A01 is in the receipt. |
| P36/P37 | P36:53,158,192 and P37:38 restore validation, route and client predicates. Preserve native equivalents in ee/server/licensing/licensing.go:45–46, PremiumRoutes.tsx:15–21 and frontend/utilities/permissions/permissions.ts:8–14. Review tests independently. |
| P42 | Section 43 changes empty-key semantics again. Receipt position 42 retains it. Reject carrying that behavior into the platform. |
| Adjacent controls | 34/35/39/44 families and P41 concern presentation and catalog access. Test direct endpoints separately. P45/P49/P50/P51 tier fixtures do not authorize any premium behavior. Security review must cover native profile and Library boundaries. |
