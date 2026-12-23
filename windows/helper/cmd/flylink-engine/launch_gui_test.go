package main

import (
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
)

func TestParseArgsLaunchGui(t *testing.T) {
	action, err := parseArgs([]string{
		"service", "launch-gui", `C:\Program Files\FlyLink\FlyLink.exe`,
	})
	if err != nil || action.verb != "launch-gui" ||
		action.arg != `C:\Program Files\FlyLink\FlyLink.exe` {
		t.Fatalf("launch-gui: action=%+v err=%v", action, err)
	}
	for _, bad := range [][]string{
		{"service", "launch-gui"},
		{"service", "launch-gui", ""},
		{"service", "launch-gui", `C:\Program Files\FlyLink\FlyLink.exe`, "extra"},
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
