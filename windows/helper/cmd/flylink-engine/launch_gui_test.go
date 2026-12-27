package main

import (
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
	"time"

	"flylink/windows-helper/internal/update"
)

func TestParseArgsLaunchGui(t *testing.T) {
	action, err := parseArgs([]string{
		"service", "launch-gui", `C:\Program Files\FlyLink\FlyLink.exe`,
	})
	if err != nil || action.verb != "launch-gui" ||
		action.arg != `C:\Program Files\FlyLink\FlyLink.exe` {
		t.Fatalf("launch-gui: action=%+v err=%v", action, err)
	}
	// With [UILevel] from the MSI commit action.
	action, err = parseArgs([]string{
		"service", "launch-gui", `C:\Program Files\FlyLink\FlyLink.exe`, "2",
	})
	if err != nil || action.arg2 != "2" {
		t.Fatalf("launch-gui UILevel: action=%+v err=%v", action, err)
	}
	for _, bad := range [][]string{
		{"service", "launch-gui"},
		{"service", "launch-gui", ""},
		{"service", "launch-gui", `C:\Program Files\FlyLink\FlyLink.exe`, "extra"},
		{"service", "launch-gui", `C:\Program Files\FlyLink\FlyLink.exe`, "2x"},
		{"service", "launch-gui", `C:\Program Files\FlyLink\FlyLink.exe`, "-2"},
	} {
		if _, err := parseArgs(bad); err == nil {
			t.Fatalf("args %v must be rejected", bad)
		}
	}
}

func TestValidateLaunchGuiPath(t *testing.T) {
	// Windows paths pass on every host (isWindowsAbsPath); a Unix
	// absolute path is only absolute off Windows — filepath.IsAbs
	// rejects "/opt/..." on Windows, where the real installer
	// always passes a C:\... path.
	okPaths := []string{
		`C:\Program Files\FlyLink\FlyLink.exe`,
		`D:\Apps\FlyLink.exe`,
	}
	if runtime.GOOS != "windows" {
		okPaths = append(okPaths, "/opt/flylink/FlyLink.exe")
	}
	for _, ok := range okPaths {
		if err := validateLaunchGuiPath(ok); err != nil {
			t.Fatalf("%q must pass: %v", ok, err)
		}
	}
	for _, bad := range []string{
		"",
		"FlyLink.exe",
		`relative\FlyLink.exe`,
		`C:\Windows\System32\cmd.exe`,
		`C:\Program Files\FlyLink\flylink-engine.exe`,
		`C:\Program Files\FlyLink\FlyLink.exe.evil`,
	} {
		if err := validateLaunchGuiPath(bad); err == nil {
			t.Fatalf("%q must be refused", bad)
		}
	}
}

// service.log must rotate at the cap and keep exactly one backup:
// unbounded growth for the life of the install was the v0.1.12
// behaviour this replaces.
func TestServiceLogRotationCap(t *testing.T) {
	dir := t.TempDir()
	t.Setenv("ProgramData", dir)
	logDir := filepath.Join(dir, "FlyLinkEngine")
	if err := os.MkdirAll(logDir, 0o700); err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(logDir, "service.log")
	big := strings.Repeat("x", serviceLogMaxBytes)
	if err := os.WriteFile(path, []byte(big), 0o600); err != nil {
		t.Fatal(err)
	}
	serviceLog("after rotation %s", "marker")
	backup, err := os.Stat(path + ".1")
	if err != nil {
		t.Fatalf("backup missing: %v", err)
	}
	if backup.Size() != int64(serviceLogMaxBytes) {
		t.Fatalf("backup size=%d want %d", backup.Size(), serviceLogMaxBytes)
	}
	current, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(string(current), "after rotation marker") ||
		len(current) > 1024 {
		t.Fatalf("current log not fresh after rotation: %d bytes", len(current))
	}
	// Under the cap: no rotation, appends accumulate.
	serviceLog("second line")
	if _, err := os.Stat(path + ".1"); err != nil {
		t.Fatal(err)
	}
	current, _ = os.ReadFile(path)
	if !strings.Contains(string(current), "second line") {
		t.Fatalf("append lost: %q", current)
	}
}

// The MSI commit gate: interactive installs launch; silent
// installs launch only for a fresh installing update status
// (the watchdog's msiexec), never for plain CI /quiet.
func TestShouldLaunchGuiAfterInstall(t *testing.T) {
	now := time.UnixMilli(1_800_000_000_000)
	fresh := update.Status{State: "installing",
		StartedAtMs: now.Add(-time.Minute).UnixMilli()}
	stale := update.Status{State: "installing",
		StartedAtMs: now.Add(-update.InstallingTimeout - time.Minute).UnixMilli()}
	done := update.Status{State: "done",
		StartedAtMs: now.Add(-time.Minute).UnixMilli()}
	cases := []struct {
		name       string
		uiLevel    int
		hasUILevel bool
		st         update.Status
		mtime      time.Time
		statusOK   bool
		want       bool
	}{
		{"legacyNoUILevel", 0, false, update.Status{}, time.Time{}, false, true},
		{"passive", 3, true, update.Status{}, time.Time{}, false, true},
		{"fullUI", 5, true, update.Status{}, time.Time{}, false, true},
		{"quietCI", 2, true, update.Status{}, time.Time{}, false, false},
		{"quietUpdate", 2, true, fresh, time.Time{}, true, true},
		{"quietStaleUpdate", 2, true, stale, time.Time{}, true, false},
		{"quietDoneStatus", 2, true, done, time.Time{}, true, false},
		// Legacy status file without StartedAtMs: mtime is
		// the fallback start.
		{"quietLegacyFresh", 2, true,
			update.Status{State: "installing"},
			now.Add(-time.Minute), true, true},
		{"quietLegacyStale", 2, true,
			update.Status{State: "installing"},
			now.Add(-update.InstallingTimeout - time.Minute), true, false},
		{"quietNoTimestamps", 2, true,
			update.Status{State: "installing"}, time.Time{}, true, false},
		// Clock moved backwards: clamped, still fresh.
		{"quietFutureStart", 2, true,
			update.Status{State: "installing",
				StartedAtMs: now.Add(time.Hour).UnixMilli()},
			time.Time{}, true, true},
	}
	for _, c := range cases {
		if got := shouldLaunchGuiAfterInstall(c.uiLevel,
			c.hasUILevel, c.st, c.mtime, c.statusOK, now); got != c.want {
			t.Errorf("%s: got %v want %v", c.name, got, c.want)
		}
	}
}
