package main

import (
	"fmt"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"

	"flylink/windows-helper/internal/update"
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
// FlyLink.exe. The MSI condition (NOT REMOVE,
// FLYLINK_LAUNCH_AFTER_INSTALL<>"0") decides whether this verb
// runs at all; the verb then applies the UILevel gate itself
// (shouldLaunchGuiAfterInstall): interactive installs launch,
// silent installs launch only when they are the update
// watchdog's msiexec, so CI /quiet installs still launch
// nothing while a silent update ends with the GUI back.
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

// shouldLaunchGuiAfterInstall is the launch-gui gate. uiLevel
// is the MSI [UILevel] the commit action passes (2=/quiet,
// 3=/passive, 5=full UI); hasUILevel is false for the legacy
// no-argument form, which launches unconditionally (the old
// MSI already gated on UILevel>2 before invoking it).
//
// Silent installs normally launch nothing (CI). The exception
// is the update watchdog's own msiexec /quiet: it must end
// with the GUI relaunched, and relying on the watchdog alone
// proved fragile -- the v0.2.10 watchdog derived a nonexistent
// Engine\FlyLink.exe path, so that update never reopened the
// GUI. The MSI commit action knows the correct
// [INSTALLFOLDER]FlyLink.exe, so it launches too when a fresh
// "installing" update status proves this silent install is an
// update cycle. The watchdog's own relaunch then finds the
// GUI already alive (single-instance) and confirms success.
// A stale installing status (wedged cycle past
// InstallingTimeout) does not launch: a later unrelated
// silent install must not pop the GUI open.
func shouldLaunchGuiAfterInstall(uiLevel int, hasUILevel bool,
	st update.Status, statusMtime time.Time, statusOK bool,
	now time.Time) bool {
	if !hasUILevel || uiLevel > 2 {
		return true
	}
	if !statusOK || st.State != "installing" {
		return false
	}
	startMs := st.StartedAtMs
	if startMs <= 0 && !statusMtime.IsZero() {
		startMs = statusMtime.UnixMilli()
	}
	if startMs <= 0 {
		return false
	}
	start := time.UnixMilli(startMs)
	if start.After(now) {
		// Clock moved backwards: clamp like normalizeStatus
		// rather than treating a live install as stale.
		start = now
	}
	return now.Sub(start) <= update.InstallingTimeout
}

// launchGuiAfterInstall runs the MSI commit-action gate and
// launches when it passes. uiLevelArg is "" for the legacy
// form. A gated-out launch is success (exit 0): the MSI action
// is Return="ignore" either way, and CI silent installs must
// not log a launch failure.
func launchGuiAfterInstall(path, uiLevelArg string) error {
	if err := validateLaunchGuiPath(path); err != nil {
		return err
	}
	uiLevel, hasUILevel := 0, false
	if uiLevelArg != "" {
		n, err := strconv.Atoi(uiLevelArg)
		if err != nil {
			return fmt.Errorf("launch-gui: bad UILevel %q", uiLevelArg)
		}
		uiLevel, hasUILevel = n, true
	}
	var st update.Status
	var mtime time.Time
	statusOK := false
	if hasUILevel && uiLevel <= 2 {
		st, mtime, statusOK = update.ReadStatusFile(
			filepath.Join(updateStateDir(), "update"))
	}
	if !shouldLaunchGuiAfterInstall(uiLevel, hasUILevel,
		st, mtime, statusOK, time.Now()) {
		serviceLog("launch-gui: silent install, no fresh " +
			"installing update status; not launching")
		return nil
	}
	_, err := launchGui(path)
	return err
}

// updateStateDir mirrors loadConfig's state-dir resolution
// (FLYLINK_STATE_DIR, else ProgramData\FlyLinkEngine) without
// loading full config: the MSI commit action runs as SYSTEM
// outside the service, so the service Environment registry
// value is not in its process environment.
func updateStateDir() string {
	if dir := os.Getenv("FLYLINK_STATE_DIR"); dir != "" {
		return dir
	}
	if pd := os.Getenv("ProgramData"); pd != "" {
		return filepath.Join(pd, "FlyLinkEngine")
	}
	return filepath.Join(os.TempDir(), "flylink-engine-state")
}
