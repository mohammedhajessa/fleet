package apkmanagement

import (
	"archive/zip"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"regexp"
	"strconv"
	"strings"
	"unicode/utf16"
)

// ErrInvalidAPK indicates the uploaded file is not a valid Android APK with a
// readable binary AndroidManifest.xml and valid package metadata.
var ErrInvalidAPK = errors.New("invalid Android APK")

const (
	maxManifestBytes = 8 << 20 // 8 MiB upper bound against zip bombs

	resStringPoolType      = 0x0001
	resXMLType             = 0x0003
	resXMLResourceMapType  = 0x0180
	resXMLStartElementType = 0x0102

	stringPoolFlagUTF8 = 0x00000100

	attrResVersionCode      = 0x0101021b
	attrResVersionName      = 0x0101021c
	attrResVersionCodeMajor = 0x01010576

	typedValueString = 0x03
	typedValueIntDec = 0x10
	typedValueIntHex = 0x11
)

var validPackageNameRe = regexp.MustCompile(`^[A-Za-z_][A-Za-z_0-9]*(\.[A-Za-z_][A-Za-z_0-9]*)+$`)

// APKMetadata holds authoritative package and version information extracted
// directly from an APK's binary AndroidManifest.xml.
type APKMetadata struct {
	PackageName string
	VersionCode uint64
	VersionName string
}

// ValidPackageName validates an Android application package identifier.
func ValidPackageName(name string) bool {
	return len(name) > 0 && len(name) <= 255 && validPackageNameRe.MatchString(name)
}

// ParseAPKMetadata reads AndroidManifest.xml from an APK archive and extracts
// its package name, versionCode (including versionCodeMajor when present), and
// versionName using only Go standard library packages.
func ParseAPKMetadata(r io.ReaderAt, size int64) (APKMetadata, error) {
	if r == nil || size <= 0 {
		return APKMetadata{}, fmt.Errorf("%w: empty archive", ErrInvalidAPK)
	}
	zr, err := zip.NewReader(r, size)
	if err != nil {
		return APKMetadata{}, fmt.Errorf("%w: archive is not a valid ZIP/APK", ErrInvalidAPK)
	}
	var manifestFile *zip.File
	for _, f := range zr.File {
		if f.Name == "AndroidManifest.xml" {
			manifestFile = f
			break
		}
	}
	if manifestFile == nil {
		return APKMetadata{}, fmt.Errorf("%w: missing AndroidManifest.xml", ErrInvalidAPK)
	}
	if manifestFile.UncompressedSize64 > maxManifestBytes {
		return APKMetadata{}, fmt.Errorf("%w: AndroidManifest.xml exceeds size limit", ErrInvalidAPK)
	}
	rc, err := manifestFile.Open()
	if err != nil {
		return APKMetadata{}, fmt.Errorf("%w: could not open AndroidManifest.xml", ErrInvalidAPK)
	}
	defer rc.Close()
	data, err := io.ReadAll(io.LimitReader(rc, maxManifestBytes+1))
	if err != nil {
		return APKMetadata{}, fmt.Errorf("%w: could not read AndroidManifest.xml", ErrInvalidAPK)
	}
	if len(data) > maxManifestBytes {
		return APKMetadata{}, fmt.Errorf("%w: AndroidManifest.xml exceeds size limit", ErrInvalidAPK)
	}
	return parseBinaryManifest(data)
}

func parseBinaryManifest(data []byte) (APKMetadata, error) {
	if len(data) < 8 {
		return APKMetadata{}, fmt.Errorf("%w: truncated binary manifest", ErrInvalidAPK)
	}
	rootType := binary.LittleEndian.Uint16(data[0:2])
	rootHeader := int(binary.LittleEndian.Uint16(data[2:4]))
	rootSize := int(binary.LittleEndian.Uint32(data[4:8]))
	if rootType != resXMLType || rootHeader < 8 || rootSize < rootHeader || rootSize > len(data) {
		return APKMetadata{}, fmt.Errorf("%w: invalid binary XML header", ErrInvalidAPK)
	}

	var stringsPool []string
	var resIDs []uint32

	offset := rootHeader
	for offset+8 <= rootSize {
		chunkType := binary.LittleEndian.Uint16(data[offset : offset+2])
		headerSize := int(binary.LittleEndian.Uint16(data[offset+2 : offset+4]))
		chunkSize := int(binary.LittleEndian.Uint32(data[offset+4 : offset+8]))
		if headerSize < 8 || chunkSize < headerSize || offset+chunkSize > rootSize {
			return APKMetadata{}, fmt.Errorf("%w: malformed binary XML chunk", ErrInvalidAPK)
		}
		chunk := data[offset : offset+chunkSize]
		switch chunkType {
		case resStringPoolType:
			var err error
			stringsPool, err = parseStringPool(chunk, headerSize)
			if err != nil {
				return APKMetadata{}, err
			}
		case resXMLResourceMapType:
			body := chunk[headerSize:]
			count := len(body) / 4
			resIDs = make([]uint32, count)
			for i := 0; i < count; i++ {
				resIDs[i] = binary.LittleEndian.Uint32(body[i*4 : i*4+4])
			}
		case resXMLStartElementType:
			meta, found, err := parseManifestStartElement(chunk, headerSize, stringsPool, resIDs)
			if err != nil {
				return APKMetadata{}, err
			}
			if found {
				if !ValidPackageName(meta.PackageName) {
					return APKMetadata{}, fmt.Errorf("%w: invalid package name %q", ErrInvalidAPK, meta.PackageName)
				}
				return meta, nil
			}
		}
		offset += chunkSize
	}
	return APKMetadata{}, fmt.Errorf("%w: manifest element not found", ErrInvalidAPK)
}

func parseStringPool(chunk []byte, headerSize int) ([]string, error) {
	if headerSize < 28 || len(chunk) < 28 {
		return nil, fmt.Errorf("%w: truncated string pool header", ErrInvalidAPK)
	}
	stringCount := int(binary.LittleEndian.Uint32(chunk[8:12]))
	flags := binary.LittleEndian.Uint32(chunk[16:20])
	stringsStart := int(binary.LittleEndian.Uint32(chunk[20:24]))
	if stringCount < 0 || stringCount > 1<<20 || stringsStart < headerSize || stringsStart > len(chunk) {
		return nil, fmt.Errorf("%w: invalid string pool bounds", ErrInvalidAPK)
	}
	offsetsEnd := headerSize + stringCount*4
	if offsetsEnd > len(chunk) {
		return nil, fmt.Errorf("%w: string pool offsets out of bounds", ErrInvalidAPK)
	}
	isUTF8 := (flags & stringPoolFlagUTF8) != 0
	out := make([]string, stringCount)
	for i := 0; i < stringCount; i++ {
		rel := int(binary.LittleEndian.Uint32(chunk[headerSize+i*4 : headerSize+i*4+4]))
		pos := stringsStart + rel
		if pos < stringsStart || pos >= len(chunk) {
			return nil, fmt.Errorf("%w: string offset out of bounds", ErrInvalidAPK)
		}
		if isUTF8 {
			_, n1, ok1 := decodeUTF8Length(chunk[pos:])
			if !ok1 {
				return nil, fmt.Errorf("%w: truncated UTF-8 char length", ErrInvalidAPK)
			}
			pos += n1
			byteLen, n2, ok2 := decodeUTF8Length(chunk[pos:])
			if !ok2 || pos+n2+byteLen > len(chunk) {
				return nil, fmt.Errorf("%w: truncated UTF-8 string", ErrInvalidAPK)
			}
			out[i] = string(chunk[pos+n2 : pos+n2+byteLen])
		} else {
			charLen, n, ok := decodeUTF16Length(chunk[pos:])
			if !ok || pos+n+charLen*2 > len(chunk) {
				return nil, fmt.Errorf("%w: truncated UTF-16 string", ErrInvalidAPK)
			}
			units := make([]uint16, charLen)
			base := pos + n
			for j := 0; j < charLen; j++ {
				units[j] = binary.LittleEndian.Uint16(chunk[base+j*2 : base+j*2+2])
			}
			out[i] = string(utf16.Decode(units))
		}
	}
	return out, nil
}

func decodeUTF8Length(b []byte) (int, int, bool) {
	if len(b) < 1 {
		return 0, 0, false
	}
	first := int(b[0])
	if first&0x80 == 0 {
		return first, 1, true
	}
	if len(b) < 2 {
		return 0, 0, false
	}
	return ((first & 0x7f) << 8) | int(b[1]), 2, true
}

func decodeUTF16Length(b []byte) (int, int, bool) {
	if len(b) < 2 {
		return 0, 0, false
	}
	first := int(binary.LittleEndian.Uint16(b[0:2]))
	if first&0x8000 == 0 {
		return first, 2, true
	}
	if len(b) < 4 {
		return 0, 0, false
	}
	second := int(binary.LittleEndian.Uint16(b[2:4]))
	return ((first & 0x7fff) << 16) | second, 4, true
}

func poolString(pool []string, idx uint32) string {
	if idx == 0xffffffff || int(idx) >= len(pool) {
		return ""
	}
	return pool[idx]
}

func parseManifestStartElement(chunk []byte, headerSize int, pool []string, resIDs []uint32) (APKMetadata, bool, error) {
	// ResXMLTree_attrExt starts immediately after the ResXMLTree_node header (16 bytes).
	if len(chunk) < headerSize+20 {
		return APKMetadata{}, false, fmt.Errorf("%w: truncated XML start element", ErrInvalidAPK)
	}
	ext := chunk[headerSize:]
	nameIdx := binary.LittleEndian.Uint32(ext[4:8])
	if poolString(pool, nameIdx) != "manifest" {
		return APKMetadata{}, false, nil
	}
	attrStart := int(binary.LittleEndian.Uint16(ext[8:10]))
	attrSize := int(binary.LittleEndian.Uint16(ext[10:12]))
	attrCount := int(binary.LittleEndian.Uint16(ext[12:14]))
	if attrSize < 20 || attrStart < 20 || attrStart+attrCount*attrSize > len(ext) {
		return APKMetadata{}, false, fmt.Errorf("%w: invalid manifest attributes layout", ErrInvalidAPK)
	}

	var meta APKMetadata
	var verLow uint32
	var verHigh uint32
	var hasVerLow bool

	for i := 0; i < attrCount; i++ {
		a := ext[attrStart+i*attrSize : attrStart+(i+1)*attrSize]
		attrNameIdx := binary.LittleEndian.Uint32(a[4:8])
		rawValIdx := binary.LittleEndian.Uint32(a[8:12])
		valType := a[15]
		valData := binary.LittleEndian.Uint32(a[16:20])

		attrName := poolString(pool, attrNameIdx)
		var resID uint32
		if int(attrNameIdx) < len(resIDs) {
			resID = resIDs[attrNameIdx]
		}

		readString := func() string {
			if rawValIdx != 0xffffffff {
				return poolString(pool, rawValIdx)
			}
			if valType == typedValueString {
				return poolString(pool, valData)
			}
			return ""
		}

		switch {
		case attrName == "package" && resID == 0:
			meta.PackageName = strings.TrimSpace(readString())
		case resID == attrResVersionCode || attrName == "versionCode":
			switch valType {
			case typedValueIntDec, typedValueIntHex:
				verLow = valData
				hasVerLow = true
			case typedValueString:
				if parsed, err := strconv.ParseUint(strings.TrimSpace(readString()), 10, 64); err == nil {
					meta.VersionCode = parsed
				}
			}
		case resID == attrResVersionCodeMajor || attrName == "versionCodeMajor":
			if valType == typedValueIntDec || valType == typedValueIntHex {
				verHigh = valData
			}
		case resID == attrResVersionName || attrName == "versionName":
			if s := strings.TrimSpace(readString()); s != "" {
				meta.VersionName = s
			} else if valType == typedValueIntDec || valType == typedValueIntHex {
				meta.VersionName = strconv.FormatUint(uint64(valData), 10)
			}
		}
	}

	if hasVerLow {
		meta.VersionCode = (uint64(verHigh) << 32) | uint64(verLow)
	}
	return meta, true, nil
}
