//go:build !windows

package main

import "fmt"

func launchGuiAsInteractiveUser(path string) (int, error) {
	return 0, fmt.Errorf("launch-gui: only supported on Windows")
}

// guiProcessAlive / anyGuiProcessAlive are Windows-only
// liveness probes for the update watchdog; off Windows the
// watchdog never runs, so they honestly report not-alive.
func guiProcessAlive(pid int) bool { return false }

func anyGuiProcessAlive() bool { return false }
