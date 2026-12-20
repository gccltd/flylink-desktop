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
// know which account the pipe DACL should admit. An immediate,
// impersonated MSI custom action runs `service capture-user` as the
// installing user before StartServices; it records that user's SID
// under ProgramData, and the service binds the pipe DACL to it.
// (WTS console-session lookup was tried first and crashed the
// service process on the CI runner; do not reintroduce it.)
func installUserSIDPath() string {
	dir := os.Getenv("ProgramData")
	if dir == "" {
		return ""
	}
	return filepath.Join(dir, "FlyLinkEngine", "install-user.sid")
}

func captureInstallUser() error {
	u, err := user.Current()
	if err != nil {
		return fmt.Errorf("current user: %w", err)
	}
	if !ipc.ValidSID(u.Uid) {
		return fmt.Errorf("invalid installing user SID %q", u.Uid)
	}
	path := installUserSIDPath()
	if path == "" {
		return fmt.Errorf("ProgramData not set")
	}
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		return err
	}
	if err := os.WriteFile(path, []byte(u.Uid+"\n"), 0o644); err != nil {
		return err
	}
	serviceLog("captured install user sid=%s", u.Uid)
	return nil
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
	if !ipc.ValidSID(sid) {
		return ""
	}
	return sid
}
