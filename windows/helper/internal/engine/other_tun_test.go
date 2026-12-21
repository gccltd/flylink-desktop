package engine

import (
	"net/netip"
	"testing"
)

func TestIsOtherTunGateway(t *testing.T) {
	for addr, want := range map[string]bool{
		"198.18.0.2":    true,  // Clash/mihomo TUN gateway (KS window)
		"198.19.255.1":  true,
		"198.20.0.1":    false,
		"192.168.101.1": false, // physical WLAN gateway
		"172.19.0.1":    false, // own FlyLinkTun gateway
		"10.0.0.1":      false,
	} {
		if got := IsOtherTunGateway(netip.MustParseAddr(addr)); got != want {
			t.Errorf("IsOtherTunGateway(%s) = %v, want %v", addr, got, want)
		}
	}
}
