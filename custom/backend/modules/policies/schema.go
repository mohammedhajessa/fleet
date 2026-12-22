package policies

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"math"
	"regexp"
	"sort"
	"strconv"
	"strings"
)

// EmptyPolicySHA256 matches CommandExecutor.EMPTY_POLICY_SHA256 in android-dpc
// (SHA-256 of the empty string) and signals clearing all managed profile settings.
const EmptyPolicySHA256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"

var (
	ErrInvalid         = errors.New("invalid profile request")
	ErrNotFound        = errors.New("profile not found")
	ErrConflict        = errors.New("profile name already exists")
	ErrProfileConflict = errors.New("conflicting profile settings")
)

var (
	packageNameRe = regexp.MustCompile(`^[A-Za-z_][A-Za-z_0-9]*(\.[A-Za-z_][A-Za-z_0-9]*)+$`)
	permNameRe    = regexp.MustCompile(`^[A-Za-z_][A-Za-z_0-9.]+$`)
	extSuffixRe   = regexp.MustCompile(`^[a-z0-9]{1,16}$`)
	urlPatternRe  = regexp.MustCompile(`^(https?://)?\.?[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?(?:\.[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?)*(?:/(?:[A-Za-z0-9_./~-]|%[0-9A-Fa-f]{2})*)?$`)

	boolPolicyFields = map[string]bool{
		"cameraDisabled":                  true,
		"screenCaptureDisabled":           true,
		"dataRoamingDisabled":             true,
		"smsDisabled":                     true,
		"wifiConfigDisabled":              true,
		"bluetoothConfigDisabled":         true,
		"statusBarDisabled":               true,
		"bluetoothContactSharingDisabled": true,
		"usbFileTransferDisabled":         true,
		"usbDataSignalingDisabled":        true,
		"autoTimeRequired":                true,
		"bluetoothDisabled":               true,
		"setWallpaperDisabled":            true,
		"funDisabled":                     true,
		"fleetDpcDebuggingDisabled":       true,
		"factoryResetDisabled":            true,
		"networkResetDisabled":            true,
		"fleetDpcAppsControlDisabled":     true,
	}

	passwordReqNumbers = map[string]bool{
		"passwordMinimumLength":    true,
		"passwordMinimumLetters":   true,
		"passwordMinimumUpperCase": true,
		"passwordMinimumLowerCase": true,
		"passwordMinimumNumeric":   true,
		"passwordMinimumSymbols":   true,
		"passwordMinimumNonLetter": true,
		"passwordHistoryLength":    true,
	}

	passwordQualities = map[string]bool{
		"PASSWORD_QUALITY_UNSPECIFIED":     true,
		"PASSWORD_QUALITY_SOMETHING":       true,
		"PASSWORD_QUALITY_NUMERIC":         true,
		"PASSWORD_QUALITY_NUMERIC_COMPLEX": true,
		"PASSWORD_QUALITY_ALPHABETIC":      true,
		"PASSWORD_QUALITY_ALPHANUMERIC":    true,
		"PASSWORD_QUALITY_COMPLEX":         true,
	}

	passwordComplexities = map[string]bool{
		"COMPLEXITY_NONE":   true,
		"COMPLEXITY_LOW":    true,
		"COMPLEXITY_MEDIUM": true,
		"COMPLEXITY_HIGH":   true,
	}

	passwordPolicyNumbers = map[string]bool{
		"minimumPasswordLength":     true,
		"maximumPasswordsForWipe":   true,
		"passwordExpirationTimeout": true,
		"passwordHistoryLength":     true,
	}

	keyguardFeatureNames = map[string]bool{
		"KEYGUARD_DISABLED_FEATURE_UNSPECIFIED": true,
		"CAMERA":                                true,
		"NOTIFICATIONS":                         true,
		"UNREDACTED_NOTIFICATIONS":              true,
		"TRUST_AGENTS":                          true,
		"DISABLE_FINGERPRINT":                   true,
		"DISABLE_REMOTE_INPUT":                  true,
		"FACE":                                  true,
		"IRIS":                                  true,
		"BIOMETRICS":                            true,
		"SHORTCUTS":                             true,
		"ALL_FEATURES":                          true,
	}
)

func invalidErr(format string, args ...any) error {
	return fmt.Errorf("%w: "+format, append([]any{ErrInvalid}, args...)...)
}

func decodeJSONObject(raw []byte) (map[string]any, error) {
	trimmed := bytes.TrimSpace(raw)
	if len(trimmed) == 0 {
		return nil, invalidErr("profile_json is required")
	}
	dec := json.NewDecoder(bytes.NewReader(trimmed))
	dec.UseNumber()
	var obj map[string]any
	if err := dec.Decode(&obj); err != nil {
		return nil, invalidErr("profile_json must be a valid JSON object")
	}
	if obj == nil {
		return nil, invalidErr("profile_json must be a JSON object")
	}
	if err := dec.Decode(&struct{}{}); err == nil {
		return nil, invalidErr("profile_json contains trailing data")
	}
	return obj, nil
}

func parseNonNegativeInt64(v any, allowString bool) (int64, error) {
	switch x := v.(type) {
	case json.Number:
		s := strings.TrimSpace(x.String())
		if strings.ContainsAny(s, ".eE") {
			return 0, errors.New("must be an integer")
		}
		n, err := strconv.ParseInt(s, 10, 64)
		if err != nil || n < 0 {
			return 0, errors.New("must be a nonnegative integer")
		}
		return n, nil
	case string:
		if !allowString {
			return 0, errors.New("must be an integer")
		}
		n, err := strconv.ParseInt(strings.TrimSpace(x), 10, 64)
		if err != nil || n < 0 {
			return 0, errors.New("must be a nonnegative integer")
		}
		return n, nil
	default:
		return 0, errors.New("must be a nonnegative integer")
	}
}

func stringArray(obj map[string]any, key string) ([]string, bool, error) {
	raw, ok := obj[key]
	if !ok {
		return nil, false, nil
	}
	arr, ok := raw.([]any)
	if !ok || len(arr) > 500 {
		return nil, true, invalidErr("%s must be an array of at most 500 strings", key)
	}
	seen := make(map[string]bool, len(arr))
	out := make([]string, 0, len(arr))
	for _, entry := range arr {
		s, ok := entry.(string)
		if !ok || s == "" || len(s) > 2048 {
			return nil, true, invalidErr("%s requires non-empty strings", key)
		}
		if seen[s] {
			return nil, true, invalidErr("%s contains duplicate entry %q", key, s)
		}
		seen[s] = true
		out = append(out, s)
	}
	return out, true, nil
}

func packageArray(obj map[string]any, key string) ([]string, error) {
	list, _, err := stringArray(obj, key)
	if err != nil {
		return nil, err
	}
	for _, pkg := range list {
		if !packageNameRe.MatchString(pkg) || len(pkg) > 255 {
			return nil, invalidErr("%s contains invalid Android package name %q", key, pkg)
		}
	}
	return list, nil
}

func validateBrowserPolicy(raw any) error {
	obj, ok := raw.(map[string]any)
	if !ok {
		return invalidErr("fleetDpcBrowserPolicy must be an object")
	}
	allowedKeys := map[string]bool{
		"allowedBrowsers": true,
		"blockedBrowsers": true,
		"blockMethod":     true,
		"managedBrowser":  true,
		"defaultBrowser":  true,
	}
	for k := range obj {
		if !allowedKeys[k] {
			return invalidErr("fleetDpcBrowserPolicy has unknown field %q", k)
		}
	}
	allowed, err := packageArray(obj, "allowedBrowsers")
	if err != nil {
		return err
	}
	blocked, err := packageArray(obj, "blockedBrowsers")
	if err != nil {
		return err
	}
	allowedSet := map[string]bool{}
	for _, p := range allowed {
		allowedSet[p] = true
	}
	blockedSet := map[string]bool{}
	for _, p := range blocked {
		if allowedSet[p] {
			return invalidErr("browser %q cannot be both allowed and blocked", p)
		}
		blockedSet[p] = true
	}
	if bm, ok := obj["blockMethod"]; ok {
		s, ok := bm.(string)
		if !ok || (s != "hide" && s != "suspend") {
			return invalidErr("blockMethod must be hide or suspend")
		}
	}
	if db, ok := obj["defaultBrowser"]; ok {
		s, ok := db.(string)
		if !ok || !packageNameRe.MatchString(s) {
			return invalidErr("defaultBrowser must be a valid Android package name")
		}
	}
	if mbRaw, ok := obj["managedBrowser"]; ok {
		mb, ok := mbRaw.(map[string]any)
		if !ok {
			return invalidErr("managedBrowser must be an object")
		}
		mbAllowed := map[string]bool{
			"packageName":       true,
			"urlAllowlist":      true,
			"urlBlocklist":      true,
			"incognitoDisabled": true,
			"downloads":         true,
		}
		for k := range mb {
			if !mbAllowed[k] {
				return invalidErr("managedBrowser has unknown field %q", k)
			}
		}
		pkg, ok := mb["packageName"].(string)
		if !ok || !packageNameRe.MatchString(pkg) {
			return invalidErr("managedBrowser.packageName must be a valid Android package name")
		}
		if blockedSet[pkg] || (len(allowedSet) > 0 && !allowedSet[pkg]) {
			return invalidErr("managedBrowser %q must remain accessible", pkg)
		}
		if inc, ok := mb["incognitoDisabled"]; ok {
			if _, ok := inc.(bool); !ok {
				return invalidErr("managedBrowser.incognitoDisabled must be boolean")
			}
		}
		for _, listKey := range []string{"urlAllowlist", "urlBlocklist"} {
			patterns, _, err := stringArray(mb, listKey)
			if err != nil {
				return err
			}
			for _, pat := range patterns {
				if pat != "*" && (!urlPatternRe.MatchString(pat) || strings.Contains(pat, "..")) {
					return invalidErr("%s contains unsupported URL pattern %q", listKey, pat)
				}
			}
		}
		if dlRaw, ok := mb["downloads"]; ok {
			dl, ok := dlRaw.(map[string]any)
			if !ok {
				return invalidErr("managedBrowser.downloads must be an object")
			}
			for k := range dl {
				if k != "mode" && k != "extensions" {
					return invalidErr("managedBrowser.downloads has unknown field %q", k)
				}
			}
			mode, ok := dl["mode"].(string)
			if !ok || (mode != "allow_all" && mode != "block_all" && mode != "block_apk" && mode != "block_extensions" && mode != "allow_extensions") {
				return invalidErr("managedBrowser.downloads.mode is invalid")
			}
			exts, hasExts, err := stringArray(dl, "extensions")
			if err != nil {
				return err
			}
			for _, ext := range exts {
				if !extSuffixRe.MatchString(ext) {
					return invalidErr("managedBrowser.downloads.extensions contains invalid suffix %q", ext)
				}
			}
			if strings.HasSuffix(mode, "_extensions") {
				if len(exts) == 0 {
					return invalidErr("managedBrowser.downloads.extensions required for %s", mode)
				}
			} else if hasExts {
				return invalidErr("managedBrowser.downloads.extensions only allowed for extension modes")
			}
		}
	}
	return nil
}

func validateAppInstallationPolicy(raw any) error {
	obj, ok := raw.(map[string]any)
	if !ok {
		return invalidErr("fleetDpcAppInstallationPolicy must be an object")
	}
	allowedKeys := map[string]bool{
		"userInstallationMode":        true,
		"managedInstallationsEnabled": true,
		"userUninstallDisabled":       true,
		"packages":                    true,
		"blockedPackages":             true,
		"allowedPackages":             true,
		"allowlistMode":               true,
		"permissions":                 true,
		"defaultPermissionPolicy":     true,
	}
	for k := range obj {
		if !allowedKeys[k] {
			return invalidErr("fleetDpcAppInstallationPolicy has unknown field %q", k)
		}
	}
	var installMode string
	if rawMode, ok := obj["userInstallationMode"]; ok {
		s, ok := rawMode.(string)
		if !ok || (s != "allow" && s != "block_unknown_sources" && s != "block_unknown_sources_globally" && s != "block_all") {
			return invalidErr("userInstallationMode has unsupported value")
		}
		installMode = s
	}
	if mie, ok := obj["managedInstallationsEnabled"]; ok {
		if _, ok := mie.(bool); !ok {
			return invalidErr("managedInstallationsEnabled must be boolean")
		}
	}
	if installMode == "block_all" {
		mie, has := obj["managedInstallationsEnabled"].(bool)
		if !has || mie {
			return invalidErr("userInstallationMode=block_all also blocks Fleet installs; set managedInstallationsEnabled=false explicitly")
		}
	}
	if uud, ok := obj["userUninstallDisabled"]; ok {
		if _, ok := uud.(bool); !ok {
			return invalidErr("userUninstallDisabled must be boolean")
		}
	}
	allowedPkgs, err := packageArray(obj, "allowedPackages")
	if err != nil {
		return err
	}
	if _, err := packageArray(obj, "blockedPackages"); err != nil {
		return err
	}
	if am, ok := obj["allowlistMode"]; ok {
		s, ok := am.(string)
		if !ok || (s != "visible_user_apps" && s != "launchable_user_apps") {
			return invalidErr("allowlistMode must be visible_user_apps or launchable_user_apps")
		}
	} else if len(allowedPkgs) > 0 {
		return invalidErr("allowedPackages requires allowlistMode")
	}
	if pkgsRaw, ok := obj["packages"]; ok {
		arr, ok := pkgsRaw.([]any)
		if !ok || len(arr) > 500 {
			return invalidErr("packages must be an array of at most 500 entries")
		}
		seen := map[string]bool{}
		for _, item := range arr {
			m, ok := item.(map[string]any)
			if !ok {
				return invalidErr("packages entries must be objects")
			}
			for k := range m {
				if k != "packageName" && k != "hidden" && k != "suspended" && k != "uninstallBlocked" {
					return invalidErr("packages entry has unknown field %q", k)
				}
			}
			pkg, ok := m["packageName"].(string)
			if !ok || !packageNameRe.MatchString(pkg) || seen[pkg] || len(m) < 2 {
				return invalidErr("packages entry requires unique valid packageName and at least one flag")
			}
			seen[pkg] = true
			for _, bk := range []string{"hidden", "suspended", "uninstallBlocked"} {
				if bv, ok := m[bk]; ok {
					if _, ok := bv.(bool); !ok {
						return invalidErr("packages.%s must be boolean", bk)
					}
				}
			}
		}
	}
	if dpp, ok := obj["defaultPermissionPolicy"]; ok {
		s, ok := dpp.(string)
		if !ok || (s != "prompt" && s != "auto_grant" && s != "auto_deny") {
			return invalidErr("defaultPermissionPolicy must be prompt, auto_grant, or auto_deny")
		}
	}
	if permsRaw, ok := obj["permissions"]; ok {
		arr, ok := permsRaw.([]any)
		if !ok || len(arr) > 500 {
			return invalidErr("permissions must be an array of at most 500 entries")
		}
		seen := map[string]bool{}
		for _, item := range arr {
			m, ok := item.(map[string]any)
			if !ok || len(m) != 3 {
				return invalidErr("permissions entry requires packageName, permission, and state")
			}
			pkg, ok1 := m["packageName"].(string)
			perm, ok2 := m["permission"].(string)
			st, ok3 := m["state"].(string)
			if !ok1 || !packageNameRe.MatchString(pkg) || !ok2 || !permNameRe.MatchString(perm) ||
				!ok3 || (st != "grant" && st != "deny" && st != "default") {
				return invalidErr("invalid permissions entry")
			}
			key := pkg + ":" + perm
			if seen[key] {
				return invalidErr("duplicate permission rule for %s", key)
			}
			seen[key] = true
		}
	}
	return nil
}

func validateProfileObject(obj map[string]any) error {
	if len(obj) == 0 {
		return invalidErr("profile must contain at least one supported setting")
	}
	if _, hasReq := obj["passwordRequirements"]; hasReq {
		if _, hasPol := obj["passwordPolicies"]; hasPol {
			return invalidErr("passwordRequirements and passwordPolicies cannot both control the same screen lock")
		}
	}
	_, hasBrowser := obj["fleetDpcBrowserPolicy"]
	_, hasAppInstall := obj["fleetDpcAppInstallationPolicy"]
	if (hasBrowser || hasAppInstall) && obj["fleetDpcApplications"] != nil {
		return invalidErr("fleetDpcApplications cannot be combined with fleetDpcBrowserPolicy or fleetDpcAppInstallationPolicy")
	}

	for key, val := range obj {
		switch {
		case boolPolicyFields[key]:
			if _, ok := val.(bool); !ok {
				return invalidErr("%s must be boolean", key)
			}
		case key == "maximumTimeToLock":
			if _, err := parseNonNegativeInt64(val, true); err != nil {
				return invalidErr("maximumTimeToLock %v", err)
			}
		case key == "passwordExpirationTimeout":
			if _, err := parseNonNegativeInt64(val, false); err != nil {
				return invalidErr("passwordExpirationTimeout %v", err)
			}
		case key == "keyguardDisabledFeatures":
			switch x := val.(type) {
			case []any:
				for _, item := range x {
					name, ok := item.(string)
					if !ok || !keyguardFeatureNames[name] {
						return invalidErr("keyguardDisabledFeatures contains unsupported feature name")
					}
				}
			default:
				mask, err := parseNonNegativeInt64(val, false)
				if err != nil || mask > math.MaxInt32 || (mask != math.MaxInt32 && (mask & ^int64(0x3ff)) != 0) {
					return invalidErr("keyguardDisabledFeatures must be a valid bitmask (0..1023 or 2147483647) or feature name array")
				}
			}
		case key == "passwordRequirements":
			m, ok := val.(map[string]any)
			if !ok {
				return invalidErr("passwordRequirements must be an object")
			}
			for field, fv := range m {
				if field == "passwordQuality" {
					s, ok := fv.(string)
					if !ok || !passwordQualities[s] {
						return invalidErr("unsupported passwordRequirements.passwordQuality")
					}
				} else if passwordReqNumbers[field] {
					n, err := parseNonNegativeInt64(fv, false)
					if err != nil || n > 1000 {
						return invalidErr("passwordRequirements.%s must be an integer between 0 and 1000", field)
					}
				} else {
					return invalidErr("unsupported passwordRequirements field %q", field)
				}
			}
		case key == "passwordPolicies":
			arr, ok := val.([]any)
			if !ok || len(arr) != 1 {
				return invalidErr("passwordPolicies requires a single device-scoped entry")
			}
			m, ok := arr[0].(map[string]any)
			if !ok {
				return invalidErr("passwordPolicies[0] must be an object")
			}
			for field, fv := range m {
				switch field {
				case "passwordScope":
					if s, ok := fv.(string); !ok || s != "SCOPE_DEVICE" {
						return invalidErr("passwordPolicies.passwordScope must be SCOPE_DEVICE")
					}
				case "passwordQuality":
					if s, ok := fv.(string); !ok || !passwordComplexities[s] {
						return invalidErr("unsupported passwordPolicies.passwordQuality")
					}
				default:
					if !passwordPolicyNumbers[field] {
						return invalidErr("unsupported passwordPolicies field %q", field)
					}
					if _, err := parseNonNegativeInt64(fv, false); err != nil {
						return invalidErr("passwordPolicies.%s %v", field, err)
					}
				}
			}
		case key == "fleetDpcApplications":
			arr, ok := val.([]any)
			if !ok || len(arr) > 500 {
				return invalidErr("fleetDpcApplications must be an array")
			}
			seen := map[string]bool{}
			for _, item := range arr {
				m, ok := item.(map[string]any)
				if !ok || len(m) != 2 {
					return invalidErr("fleetDpcApplications entries require only packageName and hidden")
				}
				pkg, ok1 := m["packageName"].(string)
				_, ok2 := m["hidden"].(bool)
				if !ok1 || !packageNameRe.MatchString(pkg) || seen[pkg] || !ok2 {
					return invalidErr("fleetDpcApplications entry has invalid or duplicate packageName or non-boolean hidden")
				}
				seen[pkg] = true
			}
		case key == "fleetDpcBrowserPolicy":
			if err := validateBrowserPolicy(val); err != nil {
				return err
			}
		case key == "fleetDpcAppInstallationPolicy":
			if err := validateAppInstallationPolicy(val); err != nil {
				return err
			}
		default:
			return invalidErr("unsupported Android DPC profile field %q", key)
		}
	}
	return nil
}

// ValidateProfileJSON validates raw JSON against the Android v155 DPC schema
// and returns deterministic canonical JSON plus its SHA-256 hex digest.
func ValidateProfileJSON(raw []byte) ([]byte, string, error) {
	obj, err := decodeJSONObject(raw)
	if err != nil {
		return nil, "", err
	}
	if err := validateProfileObject(obj); err != nil {
		return nil, "", err
	}
	canonical, err := json.Marshal(obj)
	if err != nil {
		return nil, "", err
	}
	sum := sha256.Sum256(canonical)
	return canonical, hex.EncodeToString(sum[:]), nil
}

// NamedProfile pairs a profile name with its validated JSON payload for merging.
type NamedProfile struct {
	ID   uint64
	Name string
	JSON []byte
}

// MergeProfiles merges all active profiles applicable to a host into a single
// canonical profile object and SHA-256 checksum. Returns (nil, EmptyPolicySHA256, nil)
// when no profiles apply so the device clears all previously managed settings.
func MergeProfiles(profiles []NamedProfile) ([]byte, string, error) {
	if len(profiles) == 0 {
		return nil, EmptyPolicySHA256, nil
	}
	ordered := append([]NamedProfile(nil), profiles...)
	sort.Slice(ordered, func(i, j int) bool { return ordered[i].ID < ordered[j].ID })

	merged := map[string]any{}
	owner := map[string]string{}
	encodedVal := map[string]string{}

	for _, p := range ordered {
		obj, err := decodeJSONObject(p.JSON)
		if err != nil {
			return nil, "", fmt.Errorf("%w: profile %q invalid: %v", ErrProfileConflict, p.Name, err)
		}
		keys := make([]string, 0, len(obj))
		for k := range obj {
			keys = append(keys, k)
		}
		sort.Strings(keys)
		for _, k := range keys {
			valBytes, err := json.Marshal(obj[k])
			if err != nil {
				return nil, "", err
			}
			valStr := string(valBytes)
			if prev, exists := encodedVal[k]; exists {
				if prev != valStr {
					return nil, "", fmt.Errorf("%w: field %q conflicts between profiles %q and %q",
						ErrProfileConflict, k, owner[k], p.Name)
				}
				continue
			}
			merged[k] = obj[k]
			owner[k] = p.Name
			encodedVal[k] = valStr
		}
	}

	if err := validateProfileObject(merged); err != nil {
		return nil, "", fmt.Errorf("%w: %v", ErrProfileConflict, err)
	}
	canonical, err := json.Marshal(merged)
	if err != nil {
		return nil, "", err
	}
	sum := sha256.Sum256(canonical)
	return canonical, hex.EncodeToString(sum[:]), nil
}

// ProfileAppliesToHost evaluates target inclusion/exclusion precedence:
// host exclude > host include > team exclude > team include > global include.
func ProfileAppliesToHost(targets []ProfileTarget, hostID, teamID uint64) bool {
	var hostInc, hostExc bool
	var teamInc, teamExc bool
	var globalInc bool
	for _, t := range targets {
		switch t.ScopeType {
		case ScopeHost:
			if t.ScopeID == hostID {
				if t.Mode == ModeExclude {
					hostExc = true
				} else if t.Mode == ModeInclude {
					hostInc = true
				}
			}
		case ScopeTeam:
			if teamID > 0 && t.ScopeID == teamID {
				if t.Mode == ModeExclude {
					teamExc = true
				} else if t.Mode == ModeInclude {
					teamInc = true
				}
			}
		case ScopeGlobal:
			if t.ScopeID == 0 && t.Mode == ModeInclude {
				globalInc = true
			}
		}
	}
	if hostExc {
		return false
	}
	if hostInc {
		return true
	}
	if teamExc {
		return false
	}
	if teamInc {
		return true
	}
	return globalInc
}
