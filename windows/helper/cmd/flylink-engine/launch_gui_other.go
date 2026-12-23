//go:build !windows

package main

import "fmt"

func launchGuiAsInteractiveUser(path string) error {
	return fmt.Errorf("launch-gui: only supported on Windows")
}
