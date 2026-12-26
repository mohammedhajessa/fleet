//go:build fleetembedded

package fleet

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"strconv"
	"strings"
	"time"

	"github.com/fleetdm/fleet/v4/server/contexts/ctxdb"
	"github.com/fleetdm/fleet/v4/server/contexts/publicip"
	native "github.com/fleetdm/fleet/v4/server/fleet"
	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
)

type dpcHardware struct {
	Manufacturer string `json:"manufacturer"`
	Model        string `json:"model"`
	SerialNumber string `json:"serial_number"`
	DeviceName   string `json:"device_name"`
	CPUType      string `json:"cpu_type"`
}

type dpcOS struct {
	Version          string `json:"android_version"`
	Patch            string `json:"security_patch_level"`
	API              int64  `json:"api_level"`
	Build            string `json:"build_fingerprint"`
	Bootloader       string `json:"bootloader_version"`
	Kernel           string `json:"device_kernel_version"`
	RAM              string `json:"ram"`
	Total            string `json:"total_storage"`
	Available        string `json:"remaining_storage"`
	IP               string `json:"ip_address"`
	MAC              string `json:"mac_address"`
	Encryption       string `json:"encryption_status"`
	Update           string `json:"system_update_status"`
	Posture          string `json:"security_posture"`
	IMEI             string `json:"imei"`
	MEID             string `json:"meid"`
	BootTimeEpochSec int64  `json:"boot_time_epoch_sec"`
	ADB              *bool  `json:"adb_enabled"`
	Passcode         *bool  `json:"passcode_protected"`
	DeviceSecure     *bool  `json:"is_device_secure"`
	PlayProtect      *bool  `json:"play_protect_enabled"`
	PostureDetails   []struct {
		Risk   string   `json:"security_risk"`
		Advice []string `json:"advice"`
	} `json:"security_posture_details"`
	Telephony []struct {
		IMEI    string `json:"imei"`
		Phone   string `json:"phone_number"`
		Carrier string `json:"carrier_name"`
		ICCID   string `json:"iccid"`
	} `json:"telephony_infos"`
}

func (os dpcOS) versionWithPatch() string {
	if os.Version == "" || os.Patch == "" {
		return os.Version
	}
	return fmt.Sprintf("%s (%s)", os.Version, os.Patch)
}

func (os dpcOS) disk() (float64, float64, float64, bool) {
	total, e1 := strconv.ParseUint(os.Total, 10, 64)
	free, e2 := strconv.ParseUint(os.Available, 10, 64)
	if e1 != nil || e2 != nil || total == 0 || free > total {
		return 0, 0, 0, false
	}
	const gib = 1 << 30
	return float64(free) / gib, 100 * float64(free) / float64(total), float64(total) / gib, true
}

func crop(s string, n int) string {
	for i := range s {
		if n == 0 {
			return s[:i]
		}
		n--
	}
	return s
}

func vital(s string) *string {
	s = strings.TrimSpace(s)
	if s == "" || strings.EqualFold(s, "unknown") || strings.HasSuffix(s, "_UNSPECIFIED") {
		return nil
	}
	return new(crop(s, native.MDMAndroidDeviceVitalMaxLength))
}

func (os dpcOS) vitals(hw dpcHardware) native.MDMAndroidDeviceVitals {
	imei := vital(os.IMEI)
	if imei == nil {
		for _, t := range os.Telephony {
			if fallback := vital(t.IMEI); fallback != nil {
				imei = fallback
				break
			}
		}
	}
	v := native.MDMAndroidDeviceVitals{
		Manufacturer: vital(hw.Manufacturer), EncryptionType: vital(os.Encryption),
		SecurityUpdateVersion: vital(os.Patch), DeviceKernelVersion: vital(os.Kernel),
		BootloaderVersion: vital(os.Bootloader), SystemUpdateStatus: vital(os.Update),
		SecurityPosture: vital(os.Posture), IMEI: imei, MEID: vital(os.MEID),
		AdbEnabled: os.ADB, PasscodeProtected: os.Passcode, PlayProtectEnabled: os.PlayProtect,
	}
	if os.API > 0 {
		v.APILevel = &os.API
	}
	if v.PasscodeProtected == nil {
		v.PasscodeProtected = os.DeviceSecure
	}
	for _, d := range os.PostureDetails {
		v.SecurityPostureDetails = append(v.SecurityPostureDetails, native.MDMAndroidPostureDetail{SecurityRisk: d.Risk, Advice: d.Advice})
	}
	for _, t := range os.Telephony {
		if t.Phone != "" || t.Carrier != "" || t.ICCID != "" {
			v.TelephonyInfos = append(v.TelephonyInfos, native.MDMAndroidTelephonyInfo{
				PhoneNumber: crop(t.Phone, native.MDMAndroidDeviceVitalMaxLength),
				CarrierName: crop(t.Carrier, native.MDMAndroidDeviceVitalMaxLength),
				ICCID:       crop(t.ICCID, native.MDMAndroidDeviceVitalMaxLength),
			})
		}
	}
	return v
}

func projectDPCSoftware(raw json.RawMessage) ([]native.Software, error) {
	var report struct {
		Apps *[]struct {
			Package string `json:"package_name"`
			Name    string `json:"display_name"`
			Version string `json:"version_name"`
		} `json:"apps"`
	}
	if err := json.Unmarshal(raw, &report); err != nil || report.Apps == nil {
		// A missing list is not proof of an empty installed software list.
		return nil, err
	}
	out := make([]native.Software, 0, len(*report.Apps))
	for _, app := range *report.Apps {
		if app.Package == "" {
			continue
		}
		name := app.Name
		if name == "" {
			name = app.Package
		}
		out = append(out, native.Software{
			Name: crop(name, native.SoftwareNameMaxLength), Version: crop(app.Version, native.SoftwareVersionMaxLength),
			ApplicationID: new(crop(app.Package, native.SoftwareBundleIdentifierMaxLength)),
			Source:        "android_apps", Installed: true,
		})
	}
	return out, nil
}

// ProjectInventory uses only the official Fleet datastore operations and the
// same mappings as the historical heartbeat. No Custom account writes to Core.
func (a *HostAuthority) ProjectInventory(ctx context.Context, report contracts.DPCInventory) error {
	host, err := a.boundHost(ctx, report.Host)
	if err != nil {
		return err
	}
	ctx = ctxdb.BypassCachedMysql(ctxdb.RequirePrimary(ctx, true), true)
	var hw dpcHardware
	var os dpcOS
	if len(report.Hardware) != 0 && json.Unmarshal(report.Hardware, &hw) != nil ||
		len(report.OS) != 0 && json.Unmarshal(report.OS, &os) != nil {
		return errors.New("invalid DPC inventory projection")
	}
	if report.Mode != "device_owner" {
		hw.SerialNumber = ""
		os.IMEI, os.MEID, os.Telephony = "", "", nil
	}
	if strings.EqualFold(strings.TrimSpace(hw.SerialNumber), "unknown") {
		hw.SerialNumber = ""
	}
	if report.HardwareChanged {
		if hw.DeviceName != "" {
			host.Hostname, host.ComputerName = crop(hw.DeviceName, 255), crop(hw.DeviceName, 255)
		}
		host.HardwareVendor, host.HardwareModel = crop(hw.Manufacturer, 255), crop(hw.Model, 255)
		host.HardwareSerial, host.CPUType = crop(hw.SerialNumber, 255), crop(hw.CPUType, 255)
	}
	if report.OSChanged {
		if version := os.versionWithPatch(); version != "" {
			host.OSVersion = crop("Android "+version, 255)
		}
		host.Build = crop(os.Build, 255)
		if ram, err := strconv.ParseUint(os.RAM, 10, 63); err == nil {
			host.Memory = int64(ram)
		}
		if os.BootTimeEpochSec > 1_577_836_800 && os.BootTimeEpochSec <= report.SeenAt.Unix()+60 {
			bootAt := time.Unix(os.BootTimeEpochSec, 0).UTC()
			if bootAt.After(report.SeenAt) {
				bootAt = report.SeenAt.UTC()
			}
			host.LastRestartedAt = bootAt
			host.Uptime = report.SeenAt.Sub(bootAt)
		}
		host.PrimaryIP = ""
		if ip := net.ParseIP(os.IP); ip != nil && ip.IsGlobalUnicast() {
			host.PrimaryIP = ip.String()
		}
		host.PrimaryMac = ""
		if mac, err := net.ParseMAC(os.MAC); err == nil && len(mac) == 6 && mac[0]&1 == 0 {
			if s := mac.String(); s != "00:00:00:00:00:00" && s != "02:00:00:00:00:00" {
				host.PrimaryMac = s
			}
		}
	}
	host.PublicIP = ""
	if ip := net.ParseIP(publicip.FromContext(ctx)); ip != nil && ip.IsGlobalUnicast() && !ip.IsPrivate() {
		host.PublicIP = ip.String()
	}
	// Fleet's existing mobile liveness queries use both clocks and add their
	// own 60-second allowance to the host intervals. DPC pacing is independent.
	host.DistributedInterval, host.ConfigTLSRefresh = 120, 120
	host.DetailUpdatedAt, host.LabelUpdatedAt = report.SeenAt, report.SeenAt
	if err := a.DS.UpdateHost(ctx, host); err != nil {
		return err
	}
	if (report.HardwareChanged || report.OSChanged) && len(report.OS) != 0 {
		if version := os.versionWithPatch(); version != "" {
			if err := a.DS.UpdateHostOperatingSystem(ctx, host.ID, native.OperatingSystem{
				Name: "Android", Version: crop(version, 255), Platform: "android", KernelVersion: crop(os.Kernel, 255),
			}); err != nil {
				return err
			}
		}
		if err := a.DS.SetOrUpdateHostMDMAndroidDeviceVitals(ctx, host.UUID, os.vitals(hw)); err != nil {
			return err
		}
		if available, pct, total, ok := os.disk(); ok {
			if err := a.DS.SetOrUpdateHostDisksSpace(ctx, host.ID, available, pct, total, nil); err != nil {
				return err
			}
		}
	}
	if report.AppsChanged {
		software, err := projectDPCSoftware(report.Apps)
		if err != nil {
			return err
		}
		if software != nil {
			if _, err := a.DS.UpdateHostSoftware(ctx, host.ID, software); err != nil {
				return err
			}
		}
	}
	return a.DS.MarkHostsSeen(ctx, []uint{host.ID}, report.SeenAt)
}
