package main

// Compiled-in binary pins for the unified MSI (release/mihomo-pin.json
// and release/wintun-pin.json are the reviewed source of truth; these
// constants must match them — CI checks both). Fail-closed: with no
// env override the helper only ever executes/loads binaries whose
// SHA-256 equals these values. Env overrides exist for isolated
// tests with a fake engine; a production MSI never sets them.
const (
	defaultMihomoSHA256 = "91252a65f22b21fe9185872f38b58e793c994bd2a3749df2327612c827eef292" // mihomo v1.19.35 windows-amd64-v1 exe
	defaultWintunSHA256 = "e5da8447dc2c320edc0fc52fa01885c103de8c118481f683643cacc3220dafce" // wintun 0.14.1 bin/amd64/wintun.dll
)
