//go:build fleetembedded

package fleet

import (
	"encoding/json"
	"testing"
)

func TestDPCInventoryProjection(t *testing.T) {
	report := dpcOS{
		Version: "16", Patch: "2026-09-01", Total: "8589934592", Available: "2147483648",
		API: 36, ADB: new(false), Passcode: new(false), DeviceSecure: new(true),
		Encryption: "ENCRYPTION_STATUS_UNSPECIFIED",
	}
	free, pct, total, ok := report.disk()
	if report.versionWithPatch() != "16 (2026-09-01)" || !ok || free != 2 || pct != 25 || total != 8 {
		t.Fatal("wrong OS or disk projection")
	}
	report.Available = "99999999999"
	if _, _, _, ok := report.disk(); ok {
		t.Fatal("invalid disk figures were accepted")
	}
	v := report.vitals(dpcHardware{Manufacturer: "Test vendor"})
	if v.APILevel == nil || *v.APILevel != 36 || v.EncryptionType != nil || v.Manufacturer == nil ||
		v.AdbEnabled == nil || *v.AdbEnabled || v.PasscodeProtected == nil || *v.PasscodeProtected || v.PlayProtectEnabled != nil {
		t.Fatal("vitals lost reported values or confused missing and false")
	}
	for _, wire := range []string{`{}`, `{"apps":null}`} {
		if got, err := projectDPCSoftware(json.RawMessage(wire)); err != nil || got != nil {
			t.Fatal("missing software must not clear inventory")
		}
	}
	if got, err := projectDPCSoftware(json.RawMessage(`{"apps":[]}`)); err != nil || got == nil || len(got) != 0 {
		t.Fatal("explicit empty software list must differ from missing")
	}
	got, err := projectDPCSoftware(json.RawMessage(`{"apps":[{"package_name":"example.test","version_name":"1"}]}`))
	if err != nil || len(got) != 1 || got[0].Name != "example.test" || got[0].ApplicationID == nil ||
		*got[0].ApplicationID != "example.test" || got[0].Source != "android_apps" {
		t.Fatal("reported Android package was not projected")
	}
}
