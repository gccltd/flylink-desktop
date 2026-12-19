package nettx

import (
	"net/netip"
	"reflect"
	"testing"
)

func TestDNSListRoundTrip(t *testing.T) {
	servers := []netip.Addr{
		netip.MustParseAddr("1.1.1.1"),
		netip.MustParseAddr("2606:4700:4700::1111"),
	}
	if got := FormatDNSList(servers); got != "1.1.1.1,2606:4700:4700::1111" {
		t.Fatalf("FormatDNSList = %q", got)
	}
	back, err := ParseDNSList(FormatDNSList(servers))
	if err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(back, servers) {
		t.Fatalf("round trip = %v, want %v", back, servers)
	}
	if got := FormatDNSList(nil); got != "" {
		t.Fatalf("FormatDNSList(nil) = %q, want empty", got)
	}
	empty, err := ParseDNSList("  ")
	if err != nil || empty != nil {
		t.Fatalf("ParseDNSList(empty) = %v, %v", empty, err)
	}
	spaced, err := ParseDNSList("8.8.8.8, 8.8.4.4")
	if err != nil || len(spaced) != 2 {
		t.Fatalf("ParseDNSList(spaced) = %v, %v", spaced, err)
	}
	if _, err := ParseDNSList("not-an-ip"); err == nil {
		t.Fatal("ParseDNSList(invalid) must error")
	}
}
