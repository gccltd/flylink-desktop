//go:build windows

package engine

import (
	"os/exec"
	"syscall"
)

// Mihomo is a console binary; never let it flash a terminal
// window when the engine runs in a user session (Yi 2026-12-23).
func hideChildWindow(cmd *exec.Cmd) {
	cmd.SysProcAttr = &syscall.SysProcAttr{
		HideWindow:    true,
		CreationFlags: 0x08000000, // CREATE_NO_WINDOW
	}
}
