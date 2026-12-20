//go:build !windows

package nettx

import (
	"errors"
	"net/netip"
)

// BestRoute is Windows-only (IP Helper API); other platforms refuse
// honestly instead of guessing a gateway.
func BestRoute(endpoint netip.Addr) (netip.Addr, int, error) {
	return netip.Addr{}, 0, errors.New("nettx: BestRoute requires Windows")
}
