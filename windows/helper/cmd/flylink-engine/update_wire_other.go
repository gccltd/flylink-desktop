//go:build !windows

package main

import "os/exec"

// detachWatchdog is a no-op off Windows (spawnUpdateWatchdog
// already refuses there); it exists so the package builds and
// tests on every host.
func detachWatchdog(cmd *exec.Cmd) {}
