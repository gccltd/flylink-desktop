package main

import (
	"testing"

	"flylink/windows-helper/internal/update"
)

// P2 regression: a watchdog that outlived the installing
// timeout must not overwrite a newer update cycle's status,
// and its version is parsed only from the fixed MSI name.
func TestWatchdogStatusGuard(t *testing.T) {
	if got := versionFromMsiName(
		`C:\ProgramData\FlyLinkEngine\update\FlinkVPN-0.2.10.msi`); got != "0.2.10" {
		t.Fatalf("versionFromMsiName = %q", got)
	}
	for _, bad := range []string{
		"FlinkVPN-.msi", "other-0.2.10.msi",
		"FlinkVPN-0.2.10.msi.exe", "FlinkVPN-v0.2.10.msi",
	} {
		if got := versionFromMsiName(bad); got != "" {
			t.Fatalf("versionFromMsiName(%q) = %q", bad, got)
		}
	}
	cases := []struct {
		existing update.Status
		mine     string
		want     bool
	}{
		{update.Status{State: "installing", Version: "0.2.10"}, "0.2.10", true},
		{update.Status{State: "installing", Version: "0.2.11"}, "0.2.10", false},
		{update.Status{State: "done", Version: "0.2.11"}, "0.2.10", false},
		{update.Status{State: "downloading", Version: "0.2.11"}, "0.2.10", false},
		{update.Status{State: "failed", Version: "0.2.11"}, "0.2.10", true},
		{update.Status{State: "idle"}, "0.2.10", true},
		{update.Status{State: "installing", Version: "0.2.11"}, "", true},
	}
	for _, c := range cases {
		if got := watchdogMayWriteStatus(c.existing, c.mine); got != c.want {
			t.Fatalf("watchdogMayWriteStatus(%+v, %q) = %v, want %v",
				c.existing, c.mine, got, c.want)
		}
	}
}
