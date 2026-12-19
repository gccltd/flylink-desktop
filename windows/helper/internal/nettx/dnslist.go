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
