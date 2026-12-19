//go:build !windows

package main

import "errors"

// The engine helper is a Windows component; on other platforms the binary
// builds (so CI can vet/test the shared logic everywhere) but refuses to
// run instead of pretending to serve.
func serve(cfg config) error {
	return errors.New("flylink-engine requires Windows (Named Pipe transport)")
}
