package main

import (
	"context"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"runtime"
	"strconv"
	"strings"
	"time"

	"flylink/windows-helper/internal/update"
)

// version is stamped by CI from the WinUI csproj <Version> so
// GUI, MSI and helper never drift (Yi round11 version alignment).
var version = "0.2.0"

func buildUpdater(cfg config, rt *helperRuntime) *update.Service {
	dir := filepath.Join(cfg.stateDir, "update")
	// rt.paths.gui, not installDir\FlyLink.exe: production
	// installDir is <install>\Engine (no FLYLINK_INSTALL_DIR),
	// so the plain join pointed the watchdog at the
	// nonexistent Engine\FlyLink.exe and the GUI never
	// relaunched after a silent update (v0.2.10 acceptance).
	gui := rt.paths.gui
	return update.New(update.Deps{
		CurrentVersion: version,
		Dir:            dir,
		GuiPath:        gui,
		StopTunnelForUpdate: func(
			beforeStop func(wasConnected bool) error) error {
			if rt.manager == nil {
				return beforeStop(false)
			}
			return rt.manager.StopForUpdate(
				context.Background(), beforeStop)
		},
		VerifySignature: verifyMsiSignature,
		SpawnWatchdog:   spawnUpdateWatchdog,
	})
}

// verifyMsiSignature mirrors the GUI pin: Authenticode Valid, or
// untrusted chain with the pinned self-signed thumbprint.
func verifyMsiSignature(path string) error {
	if runtime.GOOS != "windows" {
		return fmt.Errorf("UPDATE_NOT_CONFIGURED")
	}
	escaped := strings.ReplaceAll(path, "'", "''")
	script := "$ProgressPreference='SilentlyContinue';" +
		"$s=Get-AuthenticodeSignature -LiteralPath '" + escaped + "';" +
		"\"FLINK-SIG:$($s.Status)|$($s.SignerCertificate.Thumbprint)\""
	// Bounded: a hung PowerShell must not wedge the update in
	// "verifying" (the status timeout is the backstop, this
	// is the fast path).
	ctx, cancel := context.WithTimeout(context.Background(),
		60*time.Second)
	defer cancel()
	out, err := exec.CommandContext(ctx, "powershell.exe",
		"-NoProfile", "-NonInteractive", "-Command", script).Output()
	if err != nil {
		return fmt.Errorf("UPDATE_SIGNATURE_INVALID")
	}
	m := regexp.MustCompile(`FLINK-SIG:([A-Za-z]+)\|([0-9A-Fa-f]*)`).
		FindStringSubmatch(string(out))
	if m == nil {
		return fmt.Errorf("UPDATE_SIGNATURE_INVALID")
	}
	if strings.EqualFold(m[1], "Valid") {
		return nil
	}
	if (strings.EqualFold(m[1], "NotTrusted") ||
		strings.EqualFold(m[1], "UnknownError")) &&
		strings.EqualFold(m[2], update.TrustedThumbprint) {
		return nil
	}
	return fmt.Errorf("UPDATE_SIGNATURE_INVALID")
}

// spawnUpdateWatchdog copies this binary into the update dir and
// runs it detached: the MSI replaces and restarts the service,
// so the installer driver must live outside the install dir.
func spawnUpdateWatchdog(msiPath, guiPath, dir string) error {
	if runtime.GOOS != "windows" {
		return fmt.Errorf("UPDATE_NOT_CONFIGURED")
	}
	self, err := os.Executable()
	if err != nil {
		return err
	}
	// Per-generation copy name: truncating a fixed-name copy
	// fails (sharing violation) while a previous cycle's
	// watchdog is still running, and two watchdogs must
	// never share one binary path.
	watchdog := filepath.Join(dir, fmt.Sprintf(
		"flylink-update-watch-g%d.exe",
		generationFromMsiName(msiPath)))
	src, err := os.Open(self)
	if err != nil {
		return err
	}
	defer src.Close()
	dst, err := os.Create(watchdog)
	if err != nil {
		return err
	}
	if _, err := io.Copy(dst, src); err != nil {
		dst.Close()
		return err
	}
	if err := dst.Close(); err != nil {
		return err
	}
	cmd := exec.Command(watchdog, "service", "update-watch", msiPath, guiPath)
	// Detached + own process group: the MSI stops/restarts
	// this service mid-install, and a watchdog left in the
	// service's process group/job can be taken down with it
	// before msiexec finishes -- install half-done, GUI never
	// relaunched.
	detachWatchdog(cmd)
	if err := cmd.Start(); err != nil {
		return err
	}
	return cmd.Process.Release()
}

// versionFromMsiName extracts the target version from the
// per-generation download name FlinkVPN-<version>-g<gen>.msi
// (legacy FlinkVPN-<version>.msi still parses, generation 0)
// so the watchdog can stamp its status writes with the cycle
// they belong to. Anything else yields "" (writes stay
// unversioned and the guard treats them conservatively).
func versionFromMsiName(msiPath string) string {
	version, _ := parseMsiName(msiPath)
	return version
}

func generationFromMsiName(msiPath string) int64 {
	_, gen := parseMsiName(msiPath)
	return gen
}

func parseMsiName(msiPath string) (string, int64) {
	base := msiPath
	if i := strings.LastIndexAny(base, `\/`); i >= 0 {
		base = base[i+1:]
	}
	v := strings.TrimSuffix(strings.TrimPrefix(base, "FlinkVPN-"),
		".msi")
	if v == base {
		return "", 0
	}
	gen := int64(0)
	if i := strings.LastIndex(v, "-g"); i > 0 {
		n, err := strconv.ParseInt(v[i+2:], 10, 64)
		if err != nil || n < 0 {
			return "", 0
		}
		gen, v = n, v[:i]
	}
	if !update.ValidVersion(v) {
		return "", 0
	}
	return v, gen
}

// watchdogMayWriteStatus guards the watchdog's final status
// write against clobbering a newer update cycle: a watchdog
// that outlived the installing timeout (hung msiexec) must
// not overwrite the status of a later update that has since
// started or finished -- including a later cycle for the
// same version, distinguished by generation. The check and
// the write happen atomically under the status lock
// (update.WriteStatusFileGuarded); this is the pure guard.
func watchdogMayWriteStatus(existing update.Status,
	myVersion string, myGeneration int64, myState string) bool {
	return update.MayWriteStatus(existing, myVersion,
		myGeneration, myState)
}

// confirmGuiAlive waits until the relaunched GUI is provably
// running: its own pid alive after a startup grace period,
// or a FlyLink.exe from the installed path in the console
// session alive (single-instance: the new copy may signal
// the resident GUI and exit, which is success). Any process
// merely named FlyLink.exe -- another copy, another session,
// a reused pid -- is not success. Process creation alone is
// not success either -- a build that crashes on launch used
// to read as a completed update.
func confirmGuiAlive(pid int, guiPath string) bool {
	deadline := time.Now().Add(15 * time.Second)
	for {
		// Grace first: a GUI that dies in its first seconds
		// must not pass on an early alive sample.
		time.Sleep(3 * time.Second)
		if guiProcessAliveAtPath(pid, guiPath) ||
			anyGuiProcessAliveAtPath(guiPath) {
			return true
		}
		if time.Now().After(deadline) {
			return false
		}
	}
}

// runUpdateWatchdog is the detached installer: msiexec /quiet,
// then relaunch the GUI either way (failure = rollback to the
// old GUI in front; the reconnect marker is kept). Outcome is
// written to update-status.json for the restarted service.
// The MSI is deleted only after a confirmed-live GUI on a
// successful install; every failure keeps the MSI and the
// marker so the state stays recoverable (manual retry /
// next launch reconnect) instead of half-cleaned.
func runUpdateWatchdog(msiPath, guiPath string) error {
	// Repair the pre-fix derivation (<install>\Engine\
	// FlyLink.exe) if an older service handed it to us; the
	// GUI it names does not exist, its parent sibling does.
	if fixed := correctGuiPath(guiPath, nil); fixed != guiPath {
		serviceLog("update-watch: gui path %q does not exist, "+
			"using %q", guiPath, fixed)
		guiPath = fixed
	}
	dir := filepath.Dir(msiPath)
	version := versionFromMsiName(msiPath)
	generation := generationFromMsiName(msiPath)
	write := func(state, msg string) bool {
		st := update.Status{State: state, Version: version,
			Percent: -1, Error: msg, Generation: generation,
			UpdatedAtMs: time.Now().UnixMilli()}
		wrote, err := update.WriteStatusFileGuarded(dir, st)
		if err != nil {
			serviceLog("update-watch: status write failed: %v", err)
			return false
		}
		if !wrote {
			serviceLog("update-watch: keeping newer cycle "+
				"status, not overwriting with %s/%s g%d",
				state, version, generation)
		}
		return wrote
	}
	// No msiexec timeout kill: killing the installer
	// mid-transaction can corrupt the install, and a hung
	// msiexec is already bounded at the status layer
	// (InstallingTimeout decays to failed; the Windows
	// Installer mutex makes a concurrent install fail fast
	// instead of double-installing).
	cmd := exec.Command("msiexec.exe", "/i", msiPath, "/quiet", "/norestart")
	err := cmd.Run()
	// Relaunch either way (success = new GUI, failure = old
	// GUI back in front), with retries: the console session /
	// token can lag the installer exit by a moment. A relaunch
	// failure -- including a GUI that starts and immediately
	// dies -- is reported as failed, never swallowed into
	// "done". The reconnect marker and the MSI are kept in
	// that case for the next manual launch / retry.
	var launchErr error
	if guiPath == "" {
		launchErr = fmt.Errorf("UPDATE_RELAUNCH_NO_GUI_PATH")
	} else {
		launchErr = fmt.Errorf("UPDATE_RELAUNCH_FAILED")
		for attempt := 0; attempt < 5; attempt++ {
			pid, lerr := launchGui(guiPath)
			if lerr == nil && confirmGuiAlive(pid, guiPath) {
				launchErr = nil
				break
			}
			if lerr != nil {
				serviceLog("update-watch: relaunch attempt "+
					"%d failed: %v", attempt+1, lerr)
			} else {
				serviceLog("update-watch: relaunched GUI "+
					"pid=%d did not stay alive (attempt %d)",
					pid, attempt+1)
			}
			time.Sleep(2 * time.Second)
		}
	}
	if err != nil {
		write("failed", "UPDATE_INSTALL_FAILED")
		return err
	}
	if launchErr != nil {
		write("failed", "UPDATE_RELAUNCH_FAILED")
		return launchErr
	}
	if write("done", "") {
		// Delete the MSI only when this cycle's done status
		// actually landed; if a newer cycle owns the status
		// now, its files are not ours to remove.
		_ = os.Remove(msiPath)
	}
	return nil
}
