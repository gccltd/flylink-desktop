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
	"strings"
	"time"

	"flylink/windows-helper/internal/engine"
	"flylink/windows-helper/internal/update"
)

// version is stamped by CI from the WinUI csproj <Version> so
// GUI, MSI and helper never drift (Yi round11 version alignment).
var version = "0.2.0"

func buildUpdater(cfg config, rt *helperRuntime) *update.Service {
	dir := filepath.Join(cfg.stateDir, "update")
	gui := ""
	if rt.paths.installDir != "" {
		gui = filepath.Join(rt.paths.installDir, "FlyLink.exe")
	}
	return update.New(update.Deps{
		CurrentVersion: version,
		Dir:            dir,
		GuiPath:        gui,
		WasConnected: func() bool {
			return rt.manager != nil &&
				rt.manager.Status().State == engine.StateConnected
		},
		StopTunnel: func() {
			if rt.manager != nil {
				_ = rt.manager.Stop(context.Background(), "silent-update")
			}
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
	out, err := exec.Command("powershell.exe", "-NoProfile",
		"-NonInteractive", "-Command", script).Output()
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
	watchdog := filepath.Join(dir, "flylink-update-watch.exe")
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

// runUpdateWatchdog is the detached installer: msiexec /quiet,
// then relaunch the GUI either way (failure = rollback to the
// old GUI in front; the reconnect marker is kept). Outcome is
// written to update-status.json for the restarted service.
func runUpdateWatchdog(msiPath, guiPath string) error {
	dir := filepath.Dir(msiPath)
	write := func(state, msg string) {
		_ = os.WriteFile(filepath.Join(dir, "update-status.json"),
			[]byte(fmt.Sprintf(`{"state":%q,"percent":-1,"error":%q}`, state, msg)), 0o644)
	}
	cmd := exec.Command("msiexec.exe", "/i", msiPath, "/quiet", "/norestart")
	err := cmd.Run()
	// Relaunch either way (success = new GUI, failure = old
	// GUI back in front), with retries: the console session /
	// token can lag the installer exit by a moment. A relaunch
	// failure is reported as failed, never swallowed into
	// "done" -- the old code ignored launchGui's error and an
	// empty guiPath alike, so the GUI simply never came back
	// while every status read success. The reconnect marker
	// is kept in that case for the next manual launch.
	var launchErr error
	if guiPath == "" {
		launchErr = fmt.Errorf("UPDATE_RELAUNCH_NO_GUI_PATH")
	} else {
		for attempt := 0; attempt < 5; attempt++ {
			if launchErr = launchGui(guiPath); launchErr == nil {
				break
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
	write("done", "")
	_ = os.Remove(msiPath)
	return nil
}
