package nettx

import (
	"fmt"
	"net/netip"
	"strings"
)

// FormatDNSList renders servers the way the Windows
// DNS_INTERFACE_SETTINGS NameServer field expects: comma-separated,
// empty string for "no static servers" (DHCP automatic).
func FormatDNSList(servers []netip.Addr) string {
	parts := make([]string, len(servers))
	for i, s := range servers {
		parts[i] = s.String()
	}
	return strings.Join(parts, ",")
}

// ParseDNSList parses a NameServer field back into addresses. Windows
// returns comma-separated values; spaces are tolerated. An empty field
// means no static servers.
func ParseDNSList(s string) ([]netip.Addr, error) {
	s = strings.TrimSpace(s)
	if s == "" {
		return nil, nil
	}
	var out []netip.Addr
	for _, part := range strings.FieldsFunc(s, func(r rune) bool {
		return r == ',' || r == ' ' || r == '\t' || r == ';'
	}) {
		addr, err := netip.ParseAddr(part)
		if err != nil {
			return nil, fmt.Errorf("nettx: parse DNS server %q: %w", part, err)
		}
		out = append(out, addr)
	}
	return out, nil
}

// DNSSetsEqual compares two DNS server lists as normalized sets:
// order-insensitive, duplicates ignored, IPv4-in-IPv6 forms
// unmapped. Windows may return the servers in a different order
// than they were set; the apply-path readback check must not fail
// a good set over ordering.
func DNSSetsEqual(a, b []netip.Addr) bool {
	set := func(list []netip.Addr) map[netip.Addr]bool {
		out := make(map[netip.Addr]bool, len(list))
		for _, addr := range list {
			out[addr.Unmap()] = true
		}
		return out
	}
	sa, sb := set(a), set(b)
	if len(sa) != len(sb) {
		return false
	}
	for addr := range sa {
		if !sb[addr] {
			return false
		}
	}
	return true
}
