package policies

import (
	"bytes"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
)

func TestValidateProfileJSON_Valid(t *testing.T) {
	cases := []struct {
		name string
		raw  string
	}{
		{
			name: "lock app info and unknown sources",
			raw: `{
				"fleetDpcAppsControlDisabled": true,
				"fleetDpcAppInstallationPolicy": {
					"userInstallationMode": "block_unknown_sources_globally",
					"userUninstallDisabled": true
				}
			}`,
		},
		{
			name: "hardware and security restrictions",
			raw: `{
				"cameraDisabled": true,
				"screenCaptureDisabled": true,
				"usbFileTransferDisabled": true,
				"fleetDpcDebuggingDisabled": true,
				"factoryResetDisabled": true,
				"networkResetDisabled": true
			}`,
		},
		{
			name: "managed browser policy",
			raw: `{
				"fleetDpcBrowserPolicy": {
					"allowedBrowsers": ["com.android.chrome"],
					"blockedBrowsers": ["org.mozilla.firefox"],
					"blockMethod": "hide",
					"defaultBrowser": "com.android.chrome",
					"managedBrowser": {
						"packageName": "com.android.chrome",
						"incognitoDisabled": true,
						"urlAllowlist": ["example.com", "https://docs.example.com/path"],
						"urlBlocklist": ["*"],
						"downloads": {"mode": "block_extensions", "extensions": ["apk", "zip"]}
					}
				}
			}`,
		},
		{
			name: "passcode policies and keyguard features",
			raw: `{
				"maximumTimeToLock": 300000,
				"passwordPolicies": [{
					"passwordScope": "SCOPE_DEVICE",
					"passwordQuality": "COMPLEXITY_MEDIUM",
					"minimumPasswordLength": 6
				}],
				"keyguardDisabledFeatures": ["CAMERA", "UNREDACTED_NOTIFICATIONS"]
			}`,
		},
		{
			name: "app installation policy with permissions",
			raw: `{
				"fleetDpcAppInstallationPolicy": {
					"userInstallationMode": "block_all",
					"managedInstallationsEnabled": false,
					"defaultPermissionPolicy": "auto_grant",
					"allowedPackages": ["com.example.work"],
					"allowlistMode": "launchable_user_apps",
					"packages": [{"packageName": "com.example.work", "uninstallBlocked": true}],
					"permissions": [{"packageName": "com.example.work", "permission": "android.permission.CAMERA", "state": "grant"}]
				}
			}`,
		},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			canonical, sum, err := ValidateProfileJSON([]byte(tc.raw))
			if err != nil {
				t.Fatalf("expected valid profile, got error: %v", err)
			}
			if len(canonical) == 0 || len(sum) != 64 {
				t.Fatalf("unexpected canonical/checksum output: len=%d sum=%q", len(canonical), sum)
			}
		})
	}
}

func TestValidateProfileJSON_Invalid(t *testing.T) {
	cases := []struct {
		name string
		raw  string
	}{
		{"empty object", `{}`},
		{"not json", `not-json`},
		{"trailing tokens", `{"cameraDisabled": true} {}`},
		{"unknown field", `{"unknownField": true}`},
		{"kiosk omitted by scope", `{"fleetDpcKiosk": {"packages": ["com.example.app"]}}`},
		{"non-bool restriction", `{"fleetDpcAppsControlDisabled": "yes"}`},
		{"conflicting password fields", `{"passwordRequirements": {"passwordMinimumLength": 6}, "passwordPolicies": [{"passwordScope": "SCOPE_DEVICE", "passwordQuality": "COMPLEXITY_MEDIUM"}]}`},
		{"fleetDpcApplications with browser policy", `{"fleetDpcApplications": [{"packageName": "com.example.app", "hidden": true}], "fleetDpcBrowserPolicy": {"blockMethod": "hide"}}`},
		{"block_all without explicit managedInstallationsEnabled false", `{"fleetDpcAppInstallationPolicy": {"userInstallationMode": "block_all"}}`},
		{"allowedPackages without allowlistMode", `{"fleetDpcAppInstallationPolicy": {"allowedPackages": ["com.example.app"]}}`},
		{"browser both allowed and blocked", `{"fleetDpcBrowserPolicy": {"allowedBrowsers": ["com.android.chrome"], "blockedBrowsers": ["com.android.chrome"]}}`},
		{"managedBrowser blocked", `{"fleetDpcBrowserPolicy": {"blockedBrowsers": ["com.android.chrome"], "managedBrowser": {"packageName": "com.android.chrome"}}}`},
		{"invalid package name", `{"fleetDpcAppInstallationPolicy": {"blockedPackages": ["not_a_package"]}}`},
		{"invalid download extension", `{"fleetDpcBrowserPolicy": {"managedBrowser": {"packageName": "com.android.chrome", "downloads": {"mode": "block_extensions", "extensions": [".apk"]}}}}`},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			if _, _, err := ValidateProfileJSON([]byte(tc.raw)); !errors.Is(err, ErrInvalid) {
				t.Fatalf("expected ErrInvalid for %s, got %v", tc.name, err)
			}
		})
	}
}

func TestMergeProfiles(t *testing.T) {
	t.Run("empty returns clear checksum", func(t *testing.T) {
		body, sum, err := MergeProfiles(nil)
		if err != nil {
			t.Fatalf("unexpected error: %v", err)
		}
		if body != nil || sum != EmptyPolicySHA256 {
			t.Fatalf("expected (nil, %s), got (%q, %s)", EmptyPolicySHA256, string(body), sum)
		}
	})

	t.Run("deterministic disjoint and identical overlap merge", func(t *testing.T) {
		p1 := NamedProfile{ID: 1, Name: "Base", JSON: []byte(`{"cameraDisabled": true, "fleetDpcAppsControlDisabled": true}`)}
		p2 := NamedProfile{ID: 2, Name: "Extra", JSON: []byte(`{"fleetDpcAppsControlDisabled": true, "screenCaptureDisabled": true}`)}
		bodyA, sumA, err := MergeProfiles([]NamedProfile{p1, p2})
		if err != nil {
			t.Fatalf("merge failed: %v", err)
		}
		bodyB, sumB, err := MergeProfiles([]NamedProfile{p2, p1})
		if err != nil {
			t.Fatalf("reverse merge failed: %v", err)
		}
		if !bytes.Equal(bodyA, bodyB) || sumA != sumB {
			t.Fatalf("merge not deterministic: %s vs %s", sumA, sumB)
		}
		var obj map[string]any
		if err := json.Unmarshal(bodyA, &obj); err != nil {
			t.Fatalf("unmarshal merged: %v", err)
		}
		if len(obj) != 3 {
			t.Fatalf("expected 3 merged keys, got %d", len(obj))
		}
	})

	t.Run("conflicting values fail with ErrProfileConflict", func(t *testing.T) {
		p1 := NamedProfile{ID: 1, Name: "AllowCam", JSON: []byte(`{"cameraDisabled": false}`)}
		p2 := NamedProfile{ID: 2, Name: "BlockCam", JSON: []byte(`{"cameraDisabled": true}`)}
		_, _, err := MergeProfiles([]NamedProfile{p1, p2})
		if !errors.Is(err, ErrProfileConflict) {
			t.Fatalf("expected ErrProfileConflict, got %v", err)
		}
		if !strings.Contains(err.Error(), "cameraDisabled") {
			t.Fatalf("expected conflict message to mention field name, got %q", err.Error())
		}
	})

	t.Run("cross-profile incompatible screen lock settings fail with ErrProfileConflict", func(t *testing.T) {
		p1 := NamedProfile{ID: 1, Name: "Req", JSON: []byte(`{"passwordRequirements": {"passwordMinimumLength": 6}}`)}
		p2 := NamedProfile{ID: 2, Name: "Pol", JSON: []byte(`{"passwordPolicies": [{"passwordScope": "SCOPE_DEVICE", "passwordQuality": "COMPLEXITY_MEDIUM"}]}`)}
		_, _, err := MergeProfiles([]NamedProfile{p1, p2})
		if !errors.Is(err, ErrProfileConflict) {
			t.Fatalf("expected ErrProfileConflict, got %v", err)
		}
	})
}

func TestProfileAppliesToHost(t *testing.T) {
	globalInc := ProfileTarget{ScopeType: ScopeGlobal, ScopeID: 0, Mode: ModeInclude}
	teamInc := ProfileTarget{ScopeType: ScopeTeam, ScopeID: 10, Mode: ModeInclude}
	teamExc := ProfileTarget{ScopeType: ScopeTeam, ScopeID: 10, Mode: ModeExclude}
	hostInc := ProfileTarget{ScopeType: ScopeHost, ScopeID: 5, Mode: ModeInclude}
	hostExc := ProfileTarget{ScopeType: ScopeHost, ScopeID: 5, Mode: ModeExclude}

	if ProfileAppliesToHost(nil, 5, 10) {
		t.Fatal("no targets should not apply")
	}
	if !ProfileAppliesToHost([]ProfileTarget{globalInc}, 5, 10) {
		t.Fatal("global include should apply")
	}
	if ProfileAppliesToHost([]ProfileTarget{globalInc, teamExc}, 5, 10) {
		t.Fatal("team exclude should override global include")
	}
	if !ProfileAppliesToHost([]ProfileTarget{globalInc, teamExc, hostInc}, 5, 10) {
		t.Fatal("host include should override team exclude")
	}
	if ProfileAppliesToHost([]ProfileTarget{globalInc, teamInc, hostInc, hostExc}, 5, 10) {
		t.Fatal("host exclude should override host include")
	}
	if ProfileAppliesToHost([]ProfileTarget{teamInc}, 5, 0) {
		t.Fatal("team target should not match unassigned host")
	}
}

func TestHandler_AuthReturns403Never401(t *testing.T) {
	denied := func(*http.Request) error { return contracts.ErrDenied }
	deniedWrite := func(*http.Request) (uint64, error) { return 0, contracts.ErrDenied }
	deniedTeam := func(*http.Request, uint64) (uint64, error) { return 0, contracts.ErrDenied }
	deniedHostRead := func(*http.Request, uint64) (contracts.Host, error) { return contracts.Host{}, contracts.ErrDenied }
	deniedHostWrite := func(*http.Request, uint64) (contracts.Host, uint64, error) { return contracts.Host{}, 0, contracts.ErrDenied }

	h := Handler{
		AuthorizeRead:        denied,
		AuthorizeGlobalWrite: deniedWrite,
		AuthorizeTeamWrite:   deniedTeam,
		AuthorizeHostRead:    deniedHostRead,
		AuthorizeHostWrite:   deniedHostWrite,
	}

	checks := []struct {
		name    string
		method  string
		path    string
		body    string
		pathVal map[string]string
		fn      http.HandlerFunc
	}{
		{"list", http.MethodGet, "/profiles", "", nil, h.ListProfilesHTTP},
		{"summary", http.MethodGet, "/profiles/summary", "", nil, h.SummaryHTTP},
		{"create", http.MethodPost, "/profiles", `{"name":"x","profile_json":{"cameraDisabled":true}}`, nil, h.CreateProfileHTTP},
		{"delete", http.MethodDelete, "/profiles/1", "", map[string]string{"profile_id": "1"}, h.DeleteProfileHTTP},
		{"host status", http.MethodGet, "/hosts/5/profile-status", "", map[string]string{"host_id": "5"}, h.HostProfileStatusHTTP},
		{"upsert team target", http.MethodPut, "/profiles/1/targets", `{"scope_type":"team","scope_id":2,"mode":"include"}`, map[string]string{"profile_id": "1"}, h.UpsertTargetHTTP},
	}

	for _, tc := range checks {
		t.Run(tc.name, func(t *testing.T) {
			req := httptest.NewRequest(tc.method, tc.path, strings.NewReader(tc.body))
			for k, v := range tc.pathVal {
				req.SetPathValue(k, v)
			}
			rec := httptest.NewRecorder()
			tc.fn(rec, req)
			if rec.Code != http.StatusForbidden {
				t.Fatalf("expected 403 Forbidden, got %d (%s)", rec.Code, rec.Body.String())
			}
		})
	}
}

func TestHandler_InvalidPayloadReturns400(t *testing.T) {
	h := Handler{
		AuthorizeRead:        func(*http.Request) error { return nil },
		AuthorizeGlobalWrite: func(*http.Request) (uint64, error) { return 1, nil },
		AuthorizeTeamWrite:   func(*http.Request, uint64) (uint64, error) { return 1, nil },
		AuthorizeHostRead:    func(*http.Request, uint64) (contracts.Host, error) { return contracts.Host{ID: 5}, nil },
		AuthorizeHostWrite:   func(*http.Request, uint64) (contracts.Host, uint64, error) { return contracts.Host{ID: 5}, 1, nil },
	}
	req := httptest.NewRequest(http.MethodPost, "/profiles", strings.NewReader(`{"unknown":1}`))
	rec := httptest.NewRecorder()
	h.CreateProfileHTTP(rec, req)
	if rec.Code != http.StatusBadRequest {
		t.Fatalf("expected 400 Bad Request, got %d (%s)", rec.Code, rec.Body.String())
	}
}

func TestAntiStormProfileReconciliation(t *testing.T) {
	now := time.Date(2026, 12, 22, 15, 0, 0, 0, time.UTC)
	desired := "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
	other := "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"

	t.Run("policy_verification_pending settled via readBack never re-pushes", func(t *testing.T) {
		row := hostStateRow{
			exists:           true,
			desiredChecksum:  desired,
			reportedChecksum: "",
			readBackChecksum: desired,
			status:           StatusPending,
			updatedAt:        now.Add(-30 * time.Minute),
		}
		if shouldPushProfile(row, desired, false, true, false, now) {
			t.Fatal("must not re-push when readBackChecksum matches desiredChecksum")
		}
	})

	t.Run("deleted profile with empty device checksum never re-pushes", func(t *testing.T) {
		row := hostStateRow{
			exists:           true,
			desiredChecksum:  EmptyPolicySHA256,
			reportedChecksum: "",
			readBackChecksum: "",
			status:           StatusNone,
			updatedAt:        now.Add(-30 * time.Minute),
		}
		if shouldPushProfile(row, EmptyPolicySHA256, false, true, false, now) {
			t.Fatal("must not re-push clear when profile is already deleted and device reports empty")
		}
	})

	t.Run("heartbeat drift inside 10-minute cooldown never re-pushes", func(t *testing.T) {
		row := hostStateRow{
			exists:           true,
			desiredChecksum:  desired,
			reportedChecksum: "",
			readBackChecksum: "",
			status:           StatusPending,
			updatedAt:        now.Add(-2 * time.Second),
		}
		if shouldPushProfile(row, desired, false, true, false, now) {
			t.Fatal("must not re-push inside driftRepairCooldown on heartbeat")
		}
	})

	t.Run("heartbeat drift with recent command never re-pushes", func(t *testing.T) {
		row := hostStateRow{
			exists:           true,
			desiredChecksum:  desired,
			reportedChecksum: "",
			readBackChecksum: "",
			status:           StatusPending,
			updatedAt:        now.Add(-20 * time.Minute),
		}
		if shouldPushProfile(row, desired, false, true, true, now) {
			t.Fatal("must not re-push while a pending or recent apply_profile command exists")
		}
	})

	t.Run("heartbeat drift after cooldown with no recent command repairs once", func(t *testing.T) {
		row := hostStateRow{
			exists:           true,
			desiredChecksum:  desired,
			reportedChecksum: "",
			readBackChecksum: "",
			status:           StatusVerified,
			updatedAt:        now.Add(-15 * time.Minute),
		}
		if !shouldPushProfile(row, desired, false, true, false, now) {
			t.Fatal("expected single drift repair push after cooldown expires")
		}
	})

	t.Run("operator mutation changing desired checksum pushes immediately", func(t *testing.T) {
		row := hostStateRow{
			exists:           true,
			desiredChecksum:  desired,
			reportedChecksum: desired,
			readBackChecksum: desired,
			status:           StatusVerified,
			updatedAt:        now.Add(-1 * time.Second),
		}
		if !shouldPushProfile(row, other, false, false, true, now) {
			t.Fatal("operator profile update must push immediately when desiredChecksum changes")
		}
		if !shouldPushProfile(row, EmptyPolicySHA256, false, false, true, now) {
			t.Fatal("operator profile delete must push clear immediately")
		}
	})
}

