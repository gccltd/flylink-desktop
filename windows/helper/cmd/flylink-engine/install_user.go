package main

import (
	"fmt"
	"os"
	"os/user"
	"path/filepath"
	"strings"

	"flylink/windows-helper/internal/ipc"
)

// Install-user SID capture: the MSI registers FlyLinkEngine as
// LocalSystem with no per-user environment, so the service cannot
// know which account the pipe DACL should admit. MSI custom actions
// record the installing user's SID under ProgramData before
// StartServices, and the service binds the pipe DACL to it.
// (WTS console-session lookup was tried first and crashed the
// service process on the CI runner; do not reintroduce it.)
//
// Two actions run, both Return="ignore" so a capture problem can
// never roll the whole install back (MSI error 1722 on a real
// upgrade, 2026-12-22):
//  1. `service capture-user`, deferred + impersonated: exact SID of
//     the installing user. On upgrade this can fail to write when
//     ProgramData\FlyLinkEngine was created by the LocalSystem
//     service / an elevated install and its ACL does not let the
//     impersonated (filtered) user token write the SID file.
//  2. `service capture-user-for "[LogonUser]"`, deferred +
//     elevated (SYSTEM): resolves the MSI LogonUser account to a
//     SID and writes the file as SYSTEM, which the directory ACL
//     cannot block. This is the fallback that makes (1) failing
//     harmless.
func installUserSIDPath() string {
	dir := os.Getenv("ProgramData")
	if dir == "" {
		return ""
	}
	return filepath.Join(dir, "FlyLinkEngine", "install-user.sid")
}

// isSystemSID reports well-known service SIDs that must never be
// recorded as the install user: binding the pipe DACL to SYSTEM
// would lock the real GUI user out. A SYSTEM-context deployment
// (LogonUser resolving to SYSTEM) keeps any previously captured
// real user instead of clobbering it.
func isSystemSID(sid string) bool {
	switch sid {
	case "S-1-5-18", // LocalSystem
		"S-1-5-19", // LocalService
		"S-1-5-20": // NetworkService
		return true
	}
	return false
}

func writeInstallUserSID(sid string) error {
	if !ipc.ValidSID(sid) {
		return fmt.Errorf("invalid installing user SID %q", sid)
	}
	path := installUserSIDPath()
	if path == "" {
		return fmt.Errorf("ProgramData not set")
	}
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		return err
	}
	if err := os.WriteFile(path, []byte(sid+"\n"), 0o644); err != nil {
		return err
	}
	serviceLog("captured install user sid=%s", sid)
	return nil
}

func captureInstallUser() error {
	u, err := user.Current()
	if err != nil {
		return fmt.Errorf("current user: %w", err)
	}
	if isSystemSID(u.Uid) {
		serviceLog("capture-user: current user is a service account (%s); keeping existing install-user.sid", u.Uid)
		return nil
	}
	return writeInstallUserSID(u.Uid)
}

// captureInstallUserFor resolves an account name (the MSI LogonUser
// property, "DOMAIN\user" or "user") to its SID and records it.
// Runs elevated from the MSI, so the write cannot be blocked by
// the ProgramData directory ACL that defeats the impersonated
// capture on upgrade.
func captureInstallUserFor(account string) error {
	account = strings.TrimSpace(account)
	if account == "" {
		serviceLog("capture-user-for: empty account; keeping existing install-user.sid")
		return nil
	}
	u, err := user.Lookup(account)
	if err != nil {
		return fmt.Errorf("lookup install user %q: %w", account, err)
	}
	if isSystemSID(u.Uid) {
		serviceLog("capture-user-for: %q is a service account (%s); keeping existing install-user.sid", account, u.Uid)
		return nil
	}
	return writeInstallUserSID(u.Uid)
}

func readInstallUserSID() string {
	path := installUserSIDPath()
	if path == "" {
		return ""
	}
	data, err := os.ReadFile(path)
	if err != nil {
		return ""
	}
	sid := strings.TrimSpace(string(data))
	if !ipc.ValidSID(sid) || isSystemSID(sid) {
		return ""
	}
	return sid
}
