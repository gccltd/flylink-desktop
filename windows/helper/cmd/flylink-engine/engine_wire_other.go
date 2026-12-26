//go:build !windows

package main

import (
	"context"
	"errors"
	"net/netip"

	"flylink/windows-helper/internal/engine"
	"flylink/windows-helper/internal/nettx"
)

// Non-Windows builds exist for CI vet/test of shared logic; the helper
// refuses to serve there (pipe_other.go), so these are never used to
// mutate a real network.
func platformBackend(func(string)) nettx.Backend { return nil }

func platformDiscover(ctx context.Context, endpoint netip.Addr) (engine.Gateway, error) {
	return engine.Gateway{}, errors.New("gateway discovery requires Windows")
}
