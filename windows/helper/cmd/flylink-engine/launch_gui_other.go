//go:build !windows

package main

import "fmt"

func launchGuiAsInteractiveUser(path string) (int, error) {
	return 0, fmt.Errorf("launch-gui: only supported on Windows")
}

// guiProcessAliveAtPath / anyGuiProcessAliveAtPath are
// Windows-only liveness probes for the update watchdog; off
// Windows the watchdog never runs, so they honestly report
// not-alive.
func guiProcessAliveAtPath(pid int, path string) bool { return false }

func anyGuiProcessAliveAtPath(path string) bool { return false }
