//go:build windows && !amd64

package nettx

import (
	"context"
	"errors"
	"net/netip"
	"testing"
)

// Non-amd64 Windows: any armed WFP plan (kill switch or DNS guard)
// fails closed with ErrKillSwitchUnsupported. Connecting there
// requires the ops gate FLYLINK_ALLOW_KILL_SWITCH=0, which arms no
// WFP and never reaches this backend (covered platform-neutrally
// by TestDNSGuardOpsGateOffInstallsNoWFP).
func TestEnableKillSwitchUnsupportedNonAMD64(t *testing.T) {
	b := WindowsBackend{}
	for name, ks := range map[string]KillSwitch{
		"dns guard":   {DNSGuard: true, TunIfIndex: 42},
		"kill switch": {Enabled: true, TunIfIndex: 42, AllowEndpoint: netip.MustParseAddr("203.0.113.10")},
	} {
		if err := b.EnableKillSwitch(context.Background(), ks); !errors.Is(err, ErrKillSwitchUnsupported) {
			t.Errorf("%s: err = %v, want ErrKillSwitchUnsupported", name, err)
		}
	}
	if err := b.DisableKillSwitch(context.Background()); err != nil {
		t.Errorf("disable must be no-op success: %v", err)
	}
}
