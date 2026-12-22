package android

import (
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
)

func TestParseDeviceAppInventoryPreservesStatesAndPermissions(t *testing.T) {
	raw := []byte(`{"apps":[
		{
			"package_name":"com.aurora.store",
			"display_name":"Aurora Store",
			"version_name":"4.8.3",
			"version_code":75,
			"managed_by_fleet":true,
			"catalog_package_name":"com.aurora.store",
			"hidden":true,
			"enabled":true,
			"suspended":false,
			"requested_permissions":["android.permission.POST_NOTIFICATIONS","android.permission.CAMERA"],
			"permission_states":{"android.permission.CAMERA":"granted","android.permission.POST_NOTIFICATIONS":"denied"}
		},
		{
			"package_name":"com.android.chrome",
			"display_name":"Chrome",
			"version_name":"131.0",
			"version_code":"131000",
			"hidden":false,
			"enabled":false,
			"suspended":true
		}
	]}`)

	apps := ParseDeviceAppInventory(raw)
	if len(apps) != 2 {
		t.Fatalf("expected 2 apps (including hidden), got %d", len(apps))
	}
	// Sorted alphabetically by DisplayName: Aurora Store, then Chrome.
	aurora := apps[0]
	if aurora.PackageName != "com.aurora.store" || !aurora.ManagedByFleet || aurora.VersionCode != 75 {
		t.Fatalf("unexpected aurora record: %+v", aurora)
	}
	if aurora.Hidden == nil || !*aurora.Hidden {
		t.Fatalf("expected aurora hidden=true, got %+v", aurora.Hidden)
	}
	if len(aurora.RequestedPermissions) != 2 || aurora.RequestedPermissions[0] != "android.permission.CAMERA" {
		t.Fatalf("expected sorted permissions, got %+v", aurora.RequestedPermissions)
	}
	if aurora.PermissionStates["android.permission.CAMERA"] != "granted" ||
		aurora.PermissionStates["android.permission.POST_NOTIFICATIONS"] != "denied" {
		t.Fatalf("unexpected permission_states: %+v", aurora.PermissionStates)
	}

	chrome := apps[1]
	if chrome.PackageName != "com.android.chrome" || chrome.VersionCode != 131000 {
		t.Fatalf("unexpected chrome record: %+v", chrome)
	}
	if chrome.Suspended == nil || !*chrome.Suspended || chrome.Enabled == nil || *chrome.Enabled {
		t.Fatalf("expected chrome suspended=true enabled=false, got suspended=%v enabled=%v", chrome.Suspended, chrome.Enabled)
	}

	if empty := ParseDeviceAppInventory([]byte(`null`)); len(empty) != 0 {
		t.Fatalf("expected empty slice for null inventory, got %d", len(empty))
	}
}

func TestBuildDeviceAppControlSpec(t *testing.T) {
	cases := []struct {
		name     string
		action   string
		pkg      string
		perm     string
		state    string
		wantType string
		wantKey  string
		wantVal  any
	}{
		{"hide", "hide", "com.android.chrome", "", "", "set_app_hidden", "hidden", true},
		{"unhide", "unhide", "com.android.chrome", "", "", "set_app_hidden", "hidden", false},
		{"suspend", "suspend", "com.android.chrome", "", "", "set_app_suspended", "suspended", true},
		{"unsuspend", "unsuspend", "com.android.chrome", "", "", "set_app_suspended", "suspended", false},
		{"disable", "disable", "com.android.chrome", "", "", "set_app_enabled", "enabled", false},
		{"enable", "enable", "com.android.chrome", "", "", "set_app_enabled", "enabled", true},
		{"launch", "launch", "com.fleet.dpc", "", "", "launch_app", "package_name", "com.fleet.dpc"},
		{"grant_perm", "set_permission", "com.android.chrome", "android.permission.CAMERA", "grant", "set_app_permission", "state", "grant"},
		{"deny_perm", "set_permission", "com.android.chrome", "android.permission.CAMERA", "deny", "set_app_permission", "state", "deny"},
		{"reset_perm", "set_permission", "com.android.chrome", "android.permission.CAMERA", "reset", "set_app_permission", "state", "reset"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			spec, err := buildDeviceAppControlSpec(tc.action, tc.pkg, tc.perm, tc.state)
			if err != nil {
				t.Fatalf("unexpected error: %v", err)
			}
			if spec.CommandType != tc.wantType {
				t.Fatalf("expected command_type %q, got %q", tc.wantType, spec.CommandType)
			}
			var decoded map[string]any
			if err := json.Unmarshal(spec.Payload, &decoded); err != nil {
				t.Fatalf("invalid json payload: %v", err)
			}
			if decoded[tc.wantKey] != tc.wantVal {
				t.Fatalf("expected payload[%q]=%v, got %v", tc.wantKey, tc.wantVal, decoded[tc.wantKey])
			}
		})
	}

	// Hide/unhide of com.fleet.dpc is allowed (toggles only MainActivity with DONT_KILL_APP).
	for _, allowed := range []string{"hide", "unhide"} {
		spec, err := buildDeviceAppControlSpec(allowed, "com.fleet.dpc", "", "")
		if err != nil || spec.CommandType != "set_app_hidden" {
			t.Fatalf("expected %s on com.fleet.dpc to succeed as set_app_hidden, got spec=%+v err=%v", allowed, spec, err)
		}
	}

	// Protected management package must never be suspended or disabled.
	for _, blocked := range []string{"suspend", "unsuspend", "disable", "enable"} {
		if _, err := buildDeviceAppControlSpec(blocked, "com.fleet.dpc", "", ""); !errors.Is(err, ErrProtectedPackage) {
			t.Fatalf("expected ErrProtectedPackage for %s on com.fleet.dpc, got %v", blocked, err)
		}
	}

	// Reject malformed inputs.
	if _, err := buildDeviceAppControlSpec("hide", "bad pkg!", "", ""); !errors.Is(err, ErrInvalid) {
		t.Fatalf("expected ErrInvalid for bad package, got %v", err)
	}
	if _, err := buildDeviceAppControlSpec("set_permission", "com.example.app", "not valid", "grant"); !errors.Is(err, ErrInvalid) {
		t.Fatalf("expected ErrInvalid for bad permission, got %v", err)
	}
	if _, err := buildDeviceAppControlSpec("set_permission", "com.example.app", "android.permission.CAMERA", "allow_all"); !errors.Is(err, ErrInvalid) {
		t.Fatalf("expected ErrInvalid for bad state, got %v", err)
	}
}

func TestBuildBulkPermissionPayloads(t *testing.T) {
	app := DeviceApp{
		PackageName: "com.fleet.dpc",
		RequestedPermissions: []string{
			"android.permission.CAMERA",
			"android.permission.POST_NOTIFICATIONS",
			"android.permission.RECORD_AUDIO",
		},
		PermissionStates: map[string]string{
			"android.permission.POST_NOTIFICATIONS": "granted",
			"android.permission.CAMERA":             "denied",
		},
	}

	locked, err := buildBulkPermissionPayloads(app, "lock_all_permissions")
	if err != nil || len(locked) != 3 {
		t.Fatalf("expected 3 locked permission payloads, got len=%d err=%v", len(locked), err)
	}
	got := map[string]string{}
	for _, raw := range locked {
		var p struct {
			PackageName string `json:"package_name"`
			Permission  string `json:"permission"`
			State       string `json:"state"`
		}
		if err := json.Unmarshal(raw, &p); err != nil {
			t.Fatalf("invalid json: %v", err)
		}
		if p.PackageName != "com.fleet.dpc" {
			t.Fatalf("unexpected package_name %q", p.PackageName)
		}
		got[p.Permission] = p.State
	}
	if got["android.permission.POST_NOTIFICATIONS"] != "grant" ||
		got["android.permission.CAMERA"] != "deny" ||
		got["android.permission.RECORD_AUDIO"] != "deny" {
		t.Fatalf("unexpected lock_all_permissions states: %+v", got)
	}

	unlocked, err := buildBulkPermissionPayloads(app, "unlock_all_permissions")
	if err != nil || len(unlocked) != 3 {
		t.Fatalf("expected 3 unlocked permission payloads, got len=%d err=%v", len(unlocked), err)
	}
	for _, raw := range unlocked {
		var p struct {
			State string `json:"state"`
		}
		_ = json.Unmarshal(raw, &p)
		if p.State != "reset" {
			t.Fatalf("expected reset state on unlock_all_permissions, got %q", p.State)
		}
	}

	if _, err := buildBulkPermissionPayloads(DeviceApp{PackageName: "com.fleet.dpc"}, "lock_all_permissions"); !errors.Is(err, ErrInvalid) {
		t.Fatalf("expected ErrInvalid when app has no permissions, got %v", err)
	}
}

func TestBuildDeviceActionSpec(t *testing.T) {
	if spec, err := buildDeviceActionSpec("lock", "", false, nil); err != nil || spec.CommandType != "lock" || spec.ExpiryInterval != "1 HOUR" {
		t.Fatalf("unexpected lock spec: %+v err=%v", spec, err)
	}
	if spec, err := buildDeviceActionSpec("reboot", "", false, nil); err != nil || spec.CommandType != "reboot" || spec.ExpiryInterval != "1 HOUR" {
		t.Fatalf("unexpected reboot spec: %+v err=%v", spec, err)
	}
	if _, err := buildDeviceActionSpec("wipe", "", false, nil); !errors.Is(err, ErrInvalid) {
		t.Fatalf("expected ErrInvalid for unconfirmed wipe, got %v", err)
	}
	if spec, err := buildDeviceActionSpec("wipe", "", true, nil); err != nil || spec.CommandType != "wipe" || spec.ExpiryInterval != "1 HOUR" {
		t.Fatalf("unexpected confirmed wipe spec: %+v err=%v", spec, err)
	}
	if spec, err := buildDeviceActionSpec("set_permission_policy", "auto_grant", false, nil); err != nil || spec.CommandType != "set_permission_policy" || spec.ExpiryInterval != "24 HOUR" {
		t.Fatalf("unexpected permission policy spec: %+v err=%v", spec, err)
	}
	if _, err := buildDeviceActionSpec("set_permission_policy", "invalid", false, nil); !errors.Is(err, ErrInvalid) {
		t.Fatalf("expected ErrInvalid for bad policy, got %v", err)
	}
}

func TestDeviceControlsHTTPAuthAndValidation(t *testing.T) {
	denyRead := func(*http.Request, uint64) (contracts.Host, error) { return contracts.Host{}, contracts.ErrDenied }
	allowHost := func(_ *http.Request, id uint64) (contracts.Host, error) {
		return contracts.Host{ID: id, UUID: "11111111-1111-4111-8111-111111111111"}, nil
	}

	t.Run("ListDeviceAppsHTTP denies unauthorized read", func(t *testing.T) {
		h := Handler{AuthorizeRead: denyRead}
		req := httptest.NewRequest(http.MethodGet, "/api/v1/fleet/android_dpc/hosts/5/device-apps", nil)
		req.SetPathValue("host_id", "5")
		rec := httptest.NewRecorder()
		h.ListDeviceAppsHTTP(rec, req)
		if rec.Code != http.StatusForbidden {
			t.Fatalf("expected 403, got %d", rec.Code)
		}
	})

	t.Run("DeviceAppActionHTTP rejects suspending com.fleet.dpc", func(t *testing.T) {
		h := Handler{AuthorizeWrite: allowHost}
		req := httptest.NewRequest(http.MethodPost, "/api/v1/fleet/android_dpc/hosts/5/device-apps/action",
			strings.NewReader(`{"action":"suspend","package_name":"com.fleet.dpc"}`))
		req.SetPathValue("host_id", "5")
		rec := httptest.NewRecorder()
		h.DeviceAppActionHTTP(rec, req)
		if rec.Code != http.StatusBadRequest || !strings.Contains(rec.Body.String(), "Fleet DPC management package") {
			t.Fatalf("expected 400 protected package error, got %d %s", rec.Code, rec.Body.String())
		}
	})

	t.Run("DeviceActionHTTP rejects wipe without confirm_wipe", func(t *testing.T) {
		h := Handler{AuthorizeWrite: allowHost}
		req := httptest.NewRequest(http.MethodPost, "/api/v1/fleet/android_dpc/hosts/5/device-actions",
			strings.NewReader(`{"action":"wipe"}`))
		req.SetPathValue("host_id", "5")
		rec := httptest.NewRecorder()
		h.DeviceActionHTTP(rec, req)
		if rec.Code != http.StatusBadRequest {
			t.Fatalf("expected 400 for unconfirmed wipe, got %d %s", rec.Code, rec.Body.String())
		}
	})

	t.Run("DeviceActionHTTP rejects unknown JSON fields", func(t *testing.T) {
		h := Handler{AuthorizeWrite: allowHost}
		req := httptest.NewRequest(http.MethodPost, "/api/v1/fleet/android_dpc/hosts/5/device-actions",
			strings.NewReader(`{"action":"lock","unexpected":true}`))
		req.SetPathValue("host_id", "5")
		rec := httptest.NewRecorder()
		h.DeviceActionHTTP(rec, req)
		if rec.Code != http.StatusBadRequest {
			t.Fatalf("expected 400 for unknown field, got %d", rec.Code)
		}
	})
}
