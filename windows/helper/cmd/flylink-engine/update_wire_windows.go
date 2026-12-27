//go:build windows

package main

import (
	"os/exec"
	"syscall"
)

// detachWatchdog puts the update watchdog in its own process
// group, detached from the service console/job, so stopping
// the service for the MSI cannot take the installer driver
// (and the GUI relaunch) down with it.
func detachWatchdog(cmd *exec.Cmd) {
	cmd.SysProcAttr = &syscall.SysProcAttr{
		CreationFlags: 0x00000008 | // DETACHED_PROCESS
			0x00000200, // CREATE_NEW_PROCESS_GROUP
	}
}
