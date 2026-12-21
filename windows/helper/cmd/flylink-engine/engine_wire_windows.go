//go:build windows

package main

import (
	"context"
	"net/netip"

	"flylink/windows-helper/internal/engine"
	"flylink/windows-helper/internal/nettx"
)

func platformBackend() nettx.Backend { return nettx.WindowsBackend{} }

func platformDiscover(ctx context.Context, endpoint netip.Addr) (engine.Gateway, error) {
	gw, ifIndex, err := nettx.BestRoute(endpoint)
	if err != nil {
		return engine.Gateway{}, err
	}
	return engine.Gateway{Addr: gw, IfIndex: ifIndex}, nil
}
