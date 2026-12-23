//go:build !windows

package main

import "errors"

// The engine helper is a Windows component; on other platforms the binary
// builds (so CI can vet/test the shared logic everywhere) but refuses to
// run instead of pretending to serve.
func serve(cfg config) error {
	return errors.New("flylink-engine requires Windows (Named Pipe transport)")
}

func isWindowsService() bool { return false }

func runAsService(cfg config) error {
	return errors.New("flylink-engine service mode requires Windows")
}

func runServiceVerb(verb string, cfg config) error {
	return errors.New("flylink-engine service verbs require Windows")
}

func applyGrantKeysURL(string) error {
	return errors.New("flylink-engine service verbs require Windows")
}

func ensureServiceRunning() error {
	return errors.New("flylink-engine service mode requires Windows")
}
