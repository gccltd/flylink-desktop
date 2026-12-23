//go:build !windows

package engine

import "os/exec"

func hideChildWindow(cmd *exec.Cmd) {}
