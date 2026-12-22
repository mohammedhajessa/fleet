package apkmanagement

import (
	"archive/zip"
	"bytes"
	"context"
	"encoding/binary"
	"errors"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
	"time"
	"unicode/utf16"

	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
)

// buildSyntheticAPK creates a valid ZIP archive containing a minimal binary
// AndroidManifest.xml with the requested package name, versionCode, major code,
// and versionName, using either UTF-8 or UTF-16 string pool encoding.
func buildSyntheticAPK(t *testing.T, pkg string, verLow, verHigh uint32, verName string, useUTF8 bool) []byte {
	t.Helper()
	poolStrings := []string{"versionCode", "versionCodeMajor", "versionName", "package", "manifest", pkg, verName}
	resMap := []uint32{attrResVersionCode, attrResVersionCodeMajor, attrResVersionName}

	var spData bytes.Buffer
	offsets := make([]uint32, len(poolStrings))
	for i, s := range poolStrings {
		offsets[i] = uint32(spData.Len())
		if useUTF8 {
			spData.WriteByte(byte(len(s)))
			spData.WriteByte(byte(len(s)))
			spData.WriteString(s)
			spData.WriteByte(0)
		} else {
			units := utf16.Encode([]rune(s))
			_ = binary.Write(&spData, binary.LittleEndian, uint16(len(units)))
			for _, u := range units {
				_ = binary.Write(&spData, binary.LittleEndian, u)
			}
			_ = binary.Write(&spData, binary.LittleEndian, uint16(0))
		}
	}
	for spData.Len()%4 != 0 {
		spData.WriteByte(0)
	}

	var spChunk bytes.Buffer
	spHeaderSize := uint16(28)
	stringsStart := uint32(spHeaderSize) + uint32(len(poolStrings)*4)
	spChunkSize := stringsStart + uint32(spData.Len())
	var flags uint32
	if useUTF8 {
		flags = stringPoolFlagUTF8
	}
	_ = binary.Write(&spChunk, binary.LittleEndian, uint16(resStringPoolType))
	_ = binary.Write(&spChunk, binary.LittleEndian, spHeaderSize)
	_ = binary.Write(&spChunk, binary.LittleEndian, spChunkSize)
	_ = binary.Write(&spChunk, binary.LittleEndian, uint32(len(poolStrings)))
	_ = binary.Write(&spChunk, binary.LittleEndian, uint32(0)) // styleCount
	_ = binary.Write(&spChunk, binary.LittleEndian, flags)
	_ = binary.Write(&spChunk, binary.LittleEndian, stringsStart)
	_ = binary.Write(&spChunk, binary.LittleEndian, uint32(0)) // stylesStart
	for _, off := range offsets {
		_ = binary.Write(&spChunk, binary.LittleEndian, off)
	}
	spChunk.Write(spData.Bytes())

	var rmChunk bytes.Buffer
	rmSize := uint32(8 + len(resMap)*4)
	_ = binary.Write(&rmChunk, binary.LittleEndian, uint16(resXMLResourceMapType))
	_ = binary.Write(&rmChunk, binary.LittleEndian, uint16(8))
	_ = binary.Write(&rmChunk, binary.LittleEndian, rmSize)
	for _, id := range resMap {
		_ = binary.Write(&rmChunk, binary.LittleEndian, id)
	}

	type attr struct {
		nameIdx uint32
		rawVal  uint32
		valType byte
		valData uint32
	}
	attrs := []attr{
		{nameIdx: 3, rawVal: 5, valType: typedValueString, valData: 5},
		{nameIdx: 0, rawVal: 0xffffffff, valType: typedValueIntDec, valData: verLow},
		{nameIdx: 2, rawVal: 6, valType: typedValueString, valData: 6},
	}
	if verHigh > 0 {
		attrs = append(attrs, attr{nameIdx: 1, rawVal: 0xffffffff, valType: typedValueIntDec, valData: verHigh})
	}

	var seChunk bytes.Buffer
	seHeaderSize := uint16(16)
	seSize := uint32(16 + 20 + len(attrs)*20)
	_ = binary.Write(&seChunk, binary.LittleEndian, uint16(resXMLStartElementType))
	_ = binary.Write(&seChunk, binary.LittleEndian, seHeaderSize)
	_ = binary.Write(&seChunk, binary.LittleEndian, seSize)
	_ = binary.Write(&seChunk, binary.LittleEndian, uint32(1))          // lineNumber
	_ = binary.Write(&seChunk, binary.LittleEndian, uint32(0xffffffff)) // comment
	_ = binary.Write(&seChunk, binary.LittleEndian, uint32(0xffffffff)) // ns
	_ = binary.Write(&seChunk, binary.LittleEndian, uint32(4))          // "manifest"
	_ = binary.Write(&seChunk, binary.LittleEndian, uint16(20))         // attrStart
	_ = binary.Write(&seChunk, binary.LittleEndian, uint16(20))         // attrSize
	_ = binary.Write(&seChunk, binary.LittleEndian, uint16(len(attrs)))
	_ = binary.Write(&seChunk, binary.LittleEndian, uint16(0)) // idIndex
	_ = binary.Write(&seChunk, binary.LittleEndian, uint16(0)) // classIndex
	_ = binary.Write(&seChunk, binary.LittleEndian, uint16(0)) // styleIndex
	for _, a := range attrs {
		_ = binary.Write(&seChunk, binary.LittleEndian, uint32(0xffffffff)) // ns
		_ = binary.Write(&seChunk, binary.LittleEndian, a.nameIdx)
		_ = binary.Write(&seChunk, binary.LittleEndian, a.rawVal)
		_ = binary.Write(&seChunk, binary.LittleEndian, uint16(8)) // typedValue size
		seChunk.WriteByte(0)                                       // res0
		seChunk.WriteByte(a.valType)
		_ = binary.Write(&seChunk, binary.LittleEndian, a.valData)
	}

	var xmlBuf bytes.Buffer
	totalSize := uint32(8 + spChunk.Len() + rmChunk.Len() + seChunk.Len())
	_ = binary.Write(&xmlBuf, binary.LittleEndian, uint16(resXMLType))
	_ = binary.Write(&xmlBuf, binary.LittleEndian, uint16(8))
	_ = binary.Write(&xmlBuf, binary.LittleEndian, totalSize)
	xmlBuf.Write(spChunk.Bytes())
	xmlBuf.Write(rmChunk.Bytes())
	xmlBuf.Write(seChunk.Bytes())

	var zipBuf bytes.Buffer
	zw := zip.NewWriter(&zipBuf)
	w, err := zw.Create("AndroidManifest.xml")
	if err != nil {
		t.Fatalf("create manifest zip entry: %v", err)
	}
	if _, err := w.Write(xmlBuf.Bytes()); err != nil {
		t.Fatalf("write manifest: %v", err)
	}
	if err := zw.Close(); err != nil {
		t.Fatalf("close zip: %v", err)
	}
	return zipBuf.Bytes()
}

func TestParseAPKMetadataSyntheticUTF8AndUTF16(t *testing.T) {
	for _, tc := range []struct {
		name    string
		useUTF8 bool
		verLow  uint32
		verHigh uint32
		wantVer uint64
	}{
		{"utf8_32bit", true, 155, 0, 155},
		{"utf16_64bit", false, 42, 3, (3 << 32) | 42},
	} {
		t.Run(tc.name, func(t *testing.T) {
			raw := buildSyntheticAPK(t, "com.example.enterprise", tc.verLow, tc.verHigh, "2.4.1", tc.useUTF8)
			meta, err := ParseAPKMetadata(bytes.NewReader(raw), int64(len(raw)))
			if err != nil {
				t.Fatalf("ParseAPKMetadata failed: %v", err)
			}
			if meta.PackageName != "com.example.enterprise" {
				t.Fatalf("package = %q, want com.example.enterprise", meta.PackageName)
			}
			if meta.VersionCode != tc.wantVer {
				t.Fatalf("versionCode = %d, want %d", meta.VersionCode, tc.wantVer)
			}
			if meta.VersionName != "2.4.1" {
				t.Fatalf("versionName = %q, want 2.4.1", meta.VersionName)
			}
		})
	}
}

func TestParseAPKMetadataRejectsInvalidInputs(t *testing.T) {
	if _, err := ParseAPKMetadata(bytes.NewReader([]byte("not-a-zip")), 9); err == nil {
		t.Fatal("expected error for non-ZIP input")
	}
	badPkg := buildSyntheticAPK(t, "../evil", 1, 0, "1.0", true)
	if _, err := ParseAPKMetadata(bytes.NewReader(badPkg), int64(len(badPkg))); err == nil {
		t.Fatal("expected error for invalid package name")
	}
}

func TestParseAPKMetadataRealV155ArtifactWhenPresent(t *testing.T) {
	apkPath := filepath.Join("..", "..", "..", "..", "artifacts", "android", "155", "fleet-dpc-155-unsigned.apk")
	f, err := os.Open(apkPath)
	if err != nil {
		t.Skipf("local unsigned v155 APK not present at %s", apkPath)
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil {
		t.Fatalf("stat: %v", err)
	}
	meta, err := ParseAPKMetadata(f, info.Size())
	if err != nil {
		t.Fatalf("ParseAPKMetadata(real v155 APK) failed: %v", err)
	}
	if meta.PackageName != "com.fleet.dpc" || meta.VersionCode != 155 || meta.VersionName != "1.0.0" {
		t.Fatalf("unexpected real v155 metadata: %+v", meta)
	}
}

func TestFileStoreStageVerifyDedupeAndRejectTraversal(t *testing.T) {
	dir := t.TempDir()
	store := FileStore{Dir: dir, MaxBytes: 1 << 20}
	raw := buildSyntheticAPK(t, "com.example.storetest", 12, 0, "1.2.0", true)

	staged, err := store.Store(bytes.NewReader(raw))
	if err != nil {
		t.Fatalf("Store failed: %v", err)
	}
	if staged.SizeBytes != uint64(len(raw)) || len(staged.SHA256) != 64 {
		t.Fatalf("unexpected staged result: %+v", staged)
	}
	// Identical re-upload succeeds idempotently.
	staged2, err := store.Store(bytes.NewReader(raw))
	if err != nil || staged2.SHA256 != staged.SHA256 {
		t.Fatalf("idempotent re-upload failed: %v, %+v", err, staged2)
	}
	// Rejects oversized uploads and cleans staging file.
	tinyStore := FileStore{Dir: dir, MaxBytes: 32}
	if _, err := tinyStore.Store(bytes.NewReader(raw)); err != ErrTooLarge {
		t.Fatalf("expected ErrTooLarge, got %v", err)
	}
	entries, err := os.ReadDir(filepath.Join(dir, ".staging"))
	if err != nil || len(entries) != 0 {
		t.Fatalf("expected clean .staging dir, got %d entries (err=%v)", len(entries), err)
	}
	// Rejects path traversal digests.
	if _, _, err := store.Open("../../etc/passwd"); err != ErrArtifactMissing {
		t.Fatalf("expected ErrArtifactMissing for traversal, got %v", err)
	}
	// Opens valid stored file.
	f, info, err := store.Open(staged.SHA256)
	if err != nil {
		t.Fatalf("Open failed: %v", err)
	}
	_ = f.Close()
	if info.Size() != int64(len(raw)) {
		t.Fatalf("size = %d, want %d", info.Size(), len(raw))
	}
}

func TestResolveEffectivePolicyPrecedence(t *testing.T) {
	if !ValidPolicy(PolicyUninstall) {
		t.Fatal("expected PolicyUninstall to be valid")
	}
	assignments := []Assignment{
		{ScopeType: ScopeGlobal, ScopeID: 0, Policy: PolicyAvailable},
		{ScopeType: ScopeTeam, ScopeID: 2, Policy: PolicyUninstall},
		{ScopeType: ScopeHost, ScopeID: 9, Policy: PolicyRequired},
	}
	// Host override beats team uninstall and global available.
	p, s := ResolveEffectivePolicy(assignments, 9, 2)
	if p != PolicyRequired || s != ScopeHost {
		t.Fatalf("host 9/team 2 = (%q,%q), want (required,host)", p, s)
	}
	// Team uninstall overrides global available.
	p, s = ResolveEffectivePolicy(assignments, 10, 2)
	if p != PolicyUninstall || s != ScopeTeam {
		t.Fatalf("host 10/team 2 = (%q,%q), want (uninstall,team)", p, s)
	}
	// Other team falls back to global.
	p, s = ResolveEffectivePolicy(assignments, 11, 3)
	if p != PolicyAvailable || s != ScopeGlobal {
		t.Fatalf("host 11/team 3 = (%q,%q), want (available,global)", p, s)
	}
	// Host uninstall overrides global required.
	hostUninstall := []Assignment{
		{ScopeType: ScopeGlobal, ScopeID: 0, Policy: PolicyRequired},
		{ScopeType: ScopeHost, ScopeID: 5, Policy: PolicyUninstall},
	}
	p, s = ResolveEffectivePolicy(hostUninstall, 5, 0)
	if p != PolicyUninstall || s != ScopeHost {
		t.Fatalf("host 5 uninstall override = (%q,%q), want (uninstall,host)", p, s)
	}
	// No matching assignment -> none.
	p, s = ResolveEffectivePolicy(nil, 11, 3)
	if p != PolicyNone || s != PolicyNone {
		t.Fatalf("empty = (%q,%q), want (none,none)", p, s)
	}
}

func TestParseInstalledAppsHandlesCatalogRemapping(t *testing.T) {
	invArray := []byte(`[
		{"package_name":"com.example.newpkg","catalog_package_name":"com.example.oldpkg","display_name":"New App","version_code":"42","version_name":"4.2","hidden":false},
		{"package_name":"com.example.direct","version_code":7,"version_name":"0.7"},
		{"package_name":"com.example.removed","version_code":3,"version_name":"0.3","hidden":true}
	]`)
	for _, sample := range [][]byte{
		invArray,
		[]byte(`{"apps":` + string(invArray) + `}`),
		[]byte(`{"app_inventory":` + string(invArray) + `}`),
	} {
		apps := ParseInstalledApps(sample)
		remapped, ok := apps["com.example.oldpkg"]
		if !ok || remapped.PackageName != "com.example.newpkg" || remapped.VersionCode != 42 || remapped.AppName != "New App" {
			t.Fatalf("unexpected remapped app: %+v (ok=%v)", remapped, ok)
		}
		direct, ok := apps["com.example.direct"]
		if !ok || direct.VersionCode != 7 {
			t.Fatalf("unexpected direct app: %+v (ok=%v)", direct, ok)
		}
		if _, hiddenPresent := apps["com.example.removed"]; hiddenPresent {
			t.Fatal("expected hidden=true app to be treated as not installed")
		}
	}
}

func TestHTTPAuthorizationAndRangeResume(t *testing.T) {
	dir := t.TempDir()
	store := FileStore{Dir: dir}
	raw := buildSyntheticAPK(t, "com.example.rangeapp", 5, 0, "1.0.5", true)
	staged, err := store.Store(bytes.NewReader(raw))
	if err != nil {
		t.Fatalf("Store: %v", err)
	}

	// Team admin / observer denied on catalog writes.
	deniedHandler := Handler{
		Service: Service{Store: store},
		AuthorizeCatalogWrite: func(*http.Request) (uint64, error) {
			return 0, contracts.ErrDenied
		},
	}
	req := httptest.NewRequest(http.MethodPost, APIPrefix+"/apps", strings.NewReader("ignored"))
	rec := httptest.NewRecorder()
	deniedHandler.CreateAppHTTP(rec, req)
	if rec.Code != http.StatusForbidden {
		t.Fatalf("denied catalog write status = %d, want 403", rec.Code)
	}

	// Range / If-Range resume behavior through http.ServeContent with strong ETag.
	file, info, err := store.Open(staged.SHA256)
	if err != nil {
		t.Fatalf("Open: %v", err)
	}
	defer file.Close()
	etag := `"` + staged.SHA256 + `"`
	rReq := httptest.NewRequest(http.MethodGet, APIPrefix+"/apps/1/apk", nil)
	rReq.Header.Set("Range", "bytes=16-63")
	rReq.Header.Set("If-Range", etag)
	rRec := httptest.NewRecorder()
	rRec.Header().Set("ETag", etag)
	rRec.Header().Set("Accept-Ranges", "bytes")
	http.ServeContent(rRec, rReq, "range.apk", info.ModTime(), file)
	if rRec.Code != http.StatusPartialContent {
		t.Fatalf("range status = %d, want 206", rRec.Code)
	}
	if !bytes.Equal(rRec.Body.Bytes(), raw[16:64]) {
		t.Fatalf("range bytes mismatch: got %d bytes", rRec.Body.Len())
	}
	if got := rRec.Header().Get("ETag"); got != etag || strings.HasPrefix(got, "W/") {
		t.Fatalf("expected strong ETag %s, got %q", etag, got)
	}
}

func TestHTTPPostAuthDeadlineExtensionAndErrorClassification(t *testing.T) {
	t.Run("CreateAppHTTP never extends deadlines when authorization denies", func(t *testing.T) {
		var extended bool
		h := Handler{
			AuthorizeCatalogWrite: func(*http.Request) (uint64, error) {
				return 0, contracts.ErrDenied
			},
		}
		req := httptest.NewRequest(http.MethodPost, "/api/v1/fleet/android_dpc/apps", nil)
		req = req.WithContext(contracts.WithTransferDeadlineExtender(req.Context(), func(r, w time.Duration) error {
			extended = true
			return nil
		}))
		rec := httptest.NewRecorder()
		h.CreateAppHTTP(rec, req)
		if rec.Code != http.StatusForbidden {
			t.Fatalf("expected 403, got %d", rec.Code)
		}
		if extended {
			t.Fatal("deadlines must not be extended when AuthorizeCatalogWrite fails")
		}
	})

	t.Run("CreateAppHTTP extends deadlines after authorization succeeds", func(t *testing.T) {
		var gotRead, gotWrite time.Duration
		h := Handler{
			Service: Service{Store: FileStore{Dir: t.TempDir()}},
			AuthorizeCatalogWrite: func(*http.Request) (uint64, error) {
				return 1, nil
			},
		}
		req := httptest.NewRequest(http.MethodPost, "/api/v1/fleet/android_dpc/apps", strings.NewReader("not-multipart"))
		req = req.WithContext(contracts.WithTransferDeadlineExtender(req.Context(), func(r, w time.Duration) error {
			gotRead, gotWrite = r, w
			return nil
		}))
		rec := httptest.NewRecorder()
		h.CreateAppHTTP(rec, req)
		if rec.Code != http.StatusBadRequest {
			t.Fatalf("expected 400 for non-multipart body, got %d", rec.Code)
		}
		if gotRead != MaxAPKUploadDuration || gotWrite != MaxAPKUploadDuration {
			t.Fatalf("expected upload deadlines (%v, %v), got (%v, %v)", MaxAPKUploadDuration, MaxAPKUploadDuration, gotRead, gotWrite)
		}
	})

	t.Run("writeError maps MaxBytesError, timeout, ENOSPC, and logs unexpected 500", func(t *testing.T) {
		var logged []string
		h := Handler{
			LogError: func(_ context.Context, op string, err error) {
				logged = append(logged, op+":"+err.Error())
			},
		}
		req := httptest.NewRequest(http.MethodPost, "/api/v1/fleet/android_dpc/apps", nil)

		rec413 := httptest.NewRecorder()
		h.writeError(rec413, req, &http.MaxBytesError{Limit: 10})
		if rec413.Code != http.StatusRequestEntityTooLarge {
			t.Fatalf("expected 413 for MaxBytesError, got %d", rec413.Code)
		}

		rec408 := httptest.NewRecorder()
		h.writeError(rec408, req, context.DeadlineExceeded)
		if rec408.Code != http.StatusRequestTimeout {
			t.Fatalf("expected 408 for DeadlineExceeded, got %d", rec408.Code)
		}

		rec507 := httptest.NewRecorder()
		h.writeError(rec507, req, syscall.ENOSPC)
		if rec507.Code != http.StatusInsufficientStorage {
			t.Fatalf("expected 507 for ENOSPC, got %d", rec507.Code)
		}

		rec500 := httptest.NewRecorder()
		h.writeError(rec500, req, errors.New("boom"))
		if rec500.Code != http.StatusInternalServerError {
			t.Fatalf("expected 500 for unexpected error, got %d", rec500.Code)
		}
		if len(logged) != 3 {
			t.Fatalf("expected 3 logged errors (408, 507, 500), got %d: %v", len(logged), logged)
		}
	})
}
