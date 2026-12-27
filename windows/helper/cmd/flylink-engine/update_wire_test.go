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
	if got := versionFromMsiName(
		`C:\ProgramData\FlyLinkEngine\update\FlinkVPN-0.2.10-g12345.msi`); got != "0.2.10" {
		t.Fatalf("versionFromMsiName gen name = %q", got)
	}
	if got := generationFromMsiName(
		`FlinkVPN-0.2.10-g12345.msi`); got != 12345 {
		t.Fatalf("generationFromMsiName = %d", got)
	}
	if got := generationFromMsiName(`FlinkVPN-0.2.10.msi`); got != 0 {
		t.Fatalf("legacy generation = %d", got)
	}
	cases := []struct {
		existing update.Status
		mine     string
		gen      int64
		state    string
		want     bool
	}{
		{update.Status{State: "installing", Version: "0.2.10"}, "0.2.10", 0, "done", true},
		{update.Status{State: "installing", Version: "0.2.11"}, "0.2.10", 0, "done", false},
		{update.Status{State: "done", Version: "0.2.11"}, "0.2.10", 0, "done", false},
		{update.Status{State: "downloading", Version: "0.2.11"}, "0.2.10", 0, "done", false},
		{update.Status{State: "failed", Version: "0.2.11"}, "0.2.10", 0, "done", true},
		{update.Status{State: "idle"}, "0.2.10", 0, "done", true},
		{update.Status{State: "installing", Version: "0.2.11"}, "", 0, "done", true},
		// Same version, newer generation: never clobber.
		{update.Status{State: "downloading", Version: "0.2.10",
			Generation: 200}, "0.2.10", 100, "done", false},
		{update.Status{State: "done", Version: "0.2.10",
			Generation: 200}, "0.2.10", 100, "done", false},
		// Legacy watchdog vs generation-stamped cycle.
		{update.Status{State: "downloading", Version: "0.2.10",
			Generation: 200}, "0.2.10", 0, "done", false},
		// Own generation may write its outcome.
		{update.Status{State: "installing", Version: "0.2.10",
			Generation: 100}, "0.2.10", 100, "done", true},
		// Same generation terminal is sticky: first verdict
		// wins, a late opposite terminal or a resurrected
		// installing cannot flip a finished cycle.
		{update.Status{State: "failed", Version: "0.2.10",
			Generation: 100}, "0.2.10", 100, "done", false},
		{update.Status{State: "done", Version: "0.2.10",
			Generation: 100}, "0.2.10", 100, "failed", false},
		{update.Status{State: "failed", Version: "0.2.10",
			Generation: 100}, "0.2.10", 100, "installing", false},
		{update.Status{State: "done", Version: "0.2.10",
			Generation: 100}, "0.2.10", 100, "done", true},
	}
	for _, c := range cases {
		if got := watchdogMayWriteStatus(c.existing, c.mine,
			c.gen, c.state); got != c.want {
			t.Fatalf("watchdogMayWriteStatus(%+v, %q) = %v, want %v",
				c.existing, c.mine, got, c.want)
		}
	}
}
