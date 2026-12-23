//go:build windows

package main

import (
	"os/exec"
	"syscall"
)

// MSI custom action: kill the running GUI before files are
// replaced, without flashing a terminal (Yi 2026-12-23).
// WixQuietExec did not kill it in CI; this binary is GUI
// subsystem and taskkill runs CREATE_NO_WINDOW.
func killGui() {
	cmd := exec.Command("taskkill.exe", "/IM", "FlyLink.exe", "/T", "/F")
	cmd.SysProcAttr = &syscall.SysProcAttr{
		HideWindow:    true,
		CreationFlags: 0x08000000,
	}
	_ = cmd.Run()
}
