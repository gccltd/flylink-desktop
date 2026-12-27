package main

import (
	"fmt"
	"path/filepath"
	"strings"
)

// MSI commit custom action `service launch-gui "<INSTALLFOLDER>
// FlyLink.exe"` (v0.1.13, Yi: manual install and capsule update
// both end with the main window open in the foreground). The
// action runs elevated as SYSTEM after InstallFinalize, so the
// GUI must be started in the interactive user's session with
// that user's ordinary (non-elevated) token — launching it as
// SYSTEM would put it in session 0 where nobody sees it, and
// launching it elevated would break drag-and-drop, the tray
// and per-user state. launchGuiAsInteractiveUser does that on
// Windows; other hosts refuse honestly.
//
// The path argument is installer-supplied, so it is validated
// before anything executes: absolute, basename exactly
// FlyLink.exe. The MSI condition (NOT REMOVE, UILevel>2,
// FLYLINK_LAUNCH_AFTER_INSTALL<>"0") decides whether this verb
// runs at all; silent/CI installs never reach it.
func validateLaunchGuiPath(path string) error {
	if strings.TrimSpace(path) == "" {
		return fmt.Errorf("launch-gui: empty path")
	}
	if !filepath.IsAbs(path) && !isWindowsAbsPath(path) {
		return fmt.Errorf("launch-gui: path must be absolute: %q", path)
	}
	base := path
	if i := strings.LastIndexAny(base, `\/`); i >= 0 {
		base = base[i+1:]
	}
	if !strings.EqualFold(base, "FlyLink.exe") {
		return fmt.Errorf("launch-gui: refusing to launch %q (only FlyLink.exe)", base)
	}
	return nil
}

// isWindowsAbsPath recognises C:\... / \\server\... shapes so the
// validator behaves the same in off-Windows unit tests.
func isWindowsAbsPath(path string) bool {
	if strings.HasPrefix(path, `\\`) {
		return true
	}
	return len(path) >= 3 &&
		((path[0] >= 'A' && path[0] <= 'Z') || (path[0] >= 'a' && path[0] <= 'z')) &&
		path[1] == ':' && (path[2] == '\\' || path[2] == '/')
}

// launchGui starts the GUI and returns its pid so callers
// that must know the GUI actually survived startup (the
// update watchdog) can confirm liveness instead of treating
// process creation as success: a new build that crashes on
// launch otherwise read as a completed update.
func launchGui(path string) (int, error) {
	if err := validateLaunchGuiPath(path); err != nil {
		return 0, err
	}
	return launchGuiAsInteractiveUser(path)
}
