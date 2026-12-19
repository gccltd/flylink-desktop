//go:build windows

package nettx

import (
	"context"
	"net/netip"
	"testing"
	"unsafe"
)

// Struct layouts must match netioapi.h exactly; a drift here corrupts
// route/DNS calls instead of failing loudly.
func TestWindowsStructSizes(t *testing.T) {
	if got := unsafe.Sizeof(sockaddrInet{}); got != 28 {
		t.Fatalf("sockaddrInet size = %d, want 28", got)
	}
	if got := unsafe.Sizeof(mibIPForwardRow2{}); got != 104 {
		t.Fatalf("mibIPForwardRow2 size = %d, want 104", got)
	}
	if got := unsafe.Sizeof(dnsInterfaceSettings{}); got != 72 {
		t.Fatalf("dnsInterfaceSettings size = %d, want 72", got)
	}
}

func TestSockaddrEncoding(t *testing.T) {
	sa := sockaddrFromAddr(netip.MustParseAddr("192.168.101.1"))
	if sa[0] != 2 || sa[1] != 0 {
		t.Fatalf("IPv4 family bytes = %v", sa[0:2])
	}
	if got := netip.AddrFrom4([4]byte(sa[4:8])); got.String() != "192.168.101.1" {
		t.Fatalf("IPv4 addr at offset 4 = %s", got)
	}
	sa6 := sockaddrFromAddr(netip.MustParseAddr("2606:4700:4700::1111"))
	if sa6[0] != 23 || sa6[1] != 0 {
		t.Fatalf("IPv6 family bytes = %v", sa6[0:2])
	}
	if got := netip.AddrFrom16([16]byte(sa6[8:24])); got.String() != "2606:4700:4700::1111" {
		t.Fatalf("IPv6 addr at offset 8 = %s", got)
	}
}

// An unusable kill switch (no TUN interface to permit) must fail
// closed before any WFP call, so this test never touches the
// machine's filtering state; actually enabling the switch is
// real-machine probe evidence only, never a unit test.
func TestKillSwitchFailsClosed(t *testing.T) {
	b := WindowsBackend{}
	err := b.EnableKillSwitch(context.Background(), KillSwitch{
		Enabled: true, AllowEndpoint: netip.MustParseAddr("203.0.113.1")})
	if err == nil {
		t.Fatal("EnableKillSwitch without TUN index succeeded, want fail-closed error")
	}
	if KillSwitchActive() {
		t.Fatal("kill switch active after failed enable")
	}
	if err := b.DisableKillSwitch(context.Background()); err != nil {
		t.Fatalf("DisableKillSwitch = %v, want nil (retry-safe)", err)
	}
	// Disabling again (Recover replay) is also a no-op success.
	if err := b.DisableKillSwitch(context.Background()); err != nil {
		t.Fatalf("second DisableKillSwitch = %v, want nil", err)
	}
}
