package apkmanagement

import (
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
)

const DefaultMaxAPKBytes int64 = 512 << 20 // 512 MiB

var (
	ErrTooLarge        = errors.New("APK exceeds configured maximum size")
	ErrArtifactMissing = errors.New("APK artifact is missing")
)

// StagedAPK holds the verified result of streaming and parsing an uploaded APK
// before committing database metadata.
type StagedAPK struct {
	SHA256    string
	SizeBytes uint64
	Metadata  APKMetadata
}

// FileStore persists immutable content-addressed APK binaries (<sha256>.apk)
// under a dedicated directory outside Git. Partial writes stay in .staging/ and
// are deleted on any error so incomplete artifacts are never served.
type FileStore struct {
	Dir      string
	MaxBytes int64
}

func (fs FileStore) maxSize() int64 {
	if fs.MaxBytes > 0 {
		return fs.MaxBytes
	}
	return DefaultMaxAPKBytes
}

func isHex64(s string) bool {
	if len(s) != 64 {
		return false
	}
	for i := 0; i < len(s); i++ {
		c := s[i]
		if !((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')) {
			return false
		}
	}
	return true
}

func (fs FileStore) artifactPath(digest string) (string, error) {
	digest = strings.ToLower(strings.TrimSpace(digest))
	if fs.Dir == "" || !isHex64(digest) {
		return "", ErrArtifactMissing
	}
	return filepath.Join(fs.Dir, digest+".apk"), nil
}

// Store streams an uploaded APK to a private staging file, computes its SHA-256
// digest, parses and validates its binary AndroidManifest.xml, fsyncs, and
// atomically publishes it at <Dir>/<sha256>.apk.
func (fs FileStore) Store(src io.Reader) (StagedAPK, error) {
	if fs.Dir == "" {
		return StagedAPK{}, errors.New("APK artifact directory is not configured")
	}
	stagingDir := filepath.Join(fs.Dir, ".staging")
	if err := os.MkdirAll(stagingDir, 0o700); err != nil {
		return StagedAPK{}, err
	}
	tmp, err := os.CreateTemp(stagingDir, "upload-*.apk.tmp")
	if err != nil {
		return StagedAPK{}, err
	}
	tmpPath := tmp.Name()
	keep := false
	defer func() {
		_ = tmp.Close()
		if !keep {
			_ = os.Remove(tmpPath)
		}
	}()
	if err := tmp.Chmod(0o600); err != nil {
		return StagedAPK{}, err
	}

	limit := fs.maxSize()
	hasher := sha256.New()
	n, err := io.Copy(io.MultiWriter(tmp, hasher), io.LimitReader(src, limit+1))
	if err != nil {
		return StagedAPK{}, err
	}
	if n == 0 {
		return StagedAPK{}, fmt.Errorf("%w: empty upload", ErrInvalidAPK)
	}
	if n > limit {
		return StagedAPK{}, ErrTooLarge
	}
	if err := tmp.Sync(); err != nil {
		return StagedAPK{}, err
	}
	meta, err := ParseAPKMetadata(tmp, n)
	if err != nil {
		return StagedAPK{}, err
	}
	digest := hex.EncodeToString(hasher.Sum(nil))
	if err := tmp.Close(); err != nil {
		return StagedAPK{}, err
	}

	finalPath, err := fs.artifactPath(digest)
	if err != nil {
		return StagedAPK{}, err
	}
	if _, statErr := os.Stat(finalPath); statErr == nil {
		// Content-addressed duplicate already published; discard staging copy.
		return StagedAPK{SHA256: digest, SizeBytes: uint64(n), Metadata: meta}, nil
	}
	if err := os.Rename(tmpPath, finalPath); err != nil {
		// Concurrent identical upload may have published the same digest first.
		if _, statErr := os.Stat(finalPath); statErr != nil {
			return StagedAPK{}, err
		}
	} else {
		keep = true
	}
	return StagedAPK{SHA256: digest, SizeBytes: uint64(n), Metadata: meta}, nil
}

// Open opens a verified immutable APK artifact by SHA-256 digest for reading.
func (fs FileStore) Open(digest string) (*os.File, os.FileInfo, error) {
	path, err := fs.artifactPath(digest)
	if err != nil {
		return nil, nil, err
	}
	f, err := os.Open(path)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return nil, nil, ErrArtifactMissing
		}
		return nil, nil, err
	}
	info, err := f.Stat()
	if err != nil || !info.Mode().IsRegular() || info.Size() <= 0 {
		_ = f.Close()
		return nil, nil, ErrArtifactMissing
	}
	return f, info, nil
}
