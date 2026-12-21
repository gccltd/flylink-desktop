package wintun

import (
	"crypto/sha256"
	"encoding/hex"
	"io"
	"os"
	"strings"

	"flylink/windows-helper/internal/engine"
)

// VerifyDLL checks the controlled-path wintun.dll exists and matches
// the required SHA-256 pin (empty pin refuses, fail-closed). Called
// before any load so a replaced DLL is refused, never executed.
func VerifyDLL(path, pinnedSHA256 string) error {
	if path == "" {
		return &engine.Error{Category: engine.CatTunFailed,
			Detail: "wintun.dll controlled path not resolved"}
	}
	f, err := os.Open(path)
	if err != nil {
		return &engine.Error{Category: engine.CatBinaryMissing,
			Detail: "wintun.dll: " + err.Error()}
	}
	defer f.Close()
	if pinnedSHA256 == "" {
		return &engine.Error{Category: engine.CatBinaryHash,
			Detail: "no SHA-256 pin configured for wintun.dll (fail-closed)"}
	}
	h := sha256.New()
	if _, err := io.Copy(h, f); err != nil {
		return &engine.Error{Category: engine.CatBinaryHash, Detail: err.Error()}
	}
	got := hex.EncodeToString(h.Sum(nil))
	if !strings.EqualFold(got, pinnedSHA256) {
		return &engine.Error{Category: engine.CatBinaryHash,
			Detail: "wintun.dll sha256=" + got + " pinned=" + pinnedSHA256}
	}
	return nil
}
