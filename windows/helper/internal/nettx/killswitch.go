package nettx

import (
	"errors"
	"fmt"
	"net/netip"
)

// ErrKillSwitchUnsupported is returned by backends that cannot express
// the kill switch (non-Windows, or Windows on an architecture whose WFP
// struct layouts this package has not verified). Enable fails closed
// with it and Apply rolls back, rather than pretending traffic is
// protected.
var ErrKillSwitchUnsupported = errors.New("nettx: kill switch backend (WFP) not supported on this platform")

// KillSwitchRule is one platform-neutral filter of the kill switch.
// The Windows backend translates rules to WFP filters in a dynamic
// session at the ALE_AUTH_CONNECT layers (outbound connect
// authorisation, IPv4 and IPv6); keeping the rule plan pure lets it be
// constructed and validated in unit tests on any OS.
//
// Arbitration: all rules live in one sublayer of maximum weight, and
// inside it the higher Weight wins. Weight is a WFP UINT8 weight-range
// index (0-15); BFE fills the low bits, so distinct ranges order
// strictly. The ranges used here, highest first:
//
//	15 permit endpoint /32 (or /128) — the tunnel's own traffic
//	14 permit TUN interface — everything already routed into the tunnel
//	13 permit loopback — local IPC, never leaves the machine
//	12 permit DHCP / NDP infrastructure — keep the physical lease and
//	   IPv6 neighbour discovery alive or the endpoint route dies too;
//	   also permit the fixed public resolvers on port 53 only (see
//	   fixedResolverPermits) so Mihomo's own direct-nameserver /
//	   default-nameserver egress is not plugged by the DNS block
//	11 block DNS (UDP/TCP 53, 853) — plugs the LAN-DNS leak: DNS via
//	   the TUN (14), to loopback (13) or to the endpoint (15) already
//	   matched a higher permit, so what reaches here is DNS leaving
//	   outside the tunnel
//	10 permit LAN (only when AllowLAN) — RFC1918, link-local, ULA,
//	   multicast/broadcast discovery; deliberately not 100.64/10
//	   (CGNAT / overlay networks are not "the LAN")
//	 0 block everything else, both families — fail closed, including
//	   IPv6 when the endpoint is IPv4 (no v6 leak around a v4 tunnel)
type KillSwitchRule struct {
	Name       string
	IPv6       bool // layer family: false = ALE_AUTH_CONNECT_V4
	Permit     bool // false = block
	Weight     uint8
	Conditions []KillSwitchCondition
}

// KillSwitchConditionKind identifies what a condition matches. All
// conditions of a rule are ANDed.
type KillSwitchConditionKind int

const (
	// CondRemotePrefix matches the remote address inside Prefix.
	CondRemotePrefix KillSwitchConditionKind = iota
	// CondTunInterface matches traffic whose local interface is the
	// TUN interface (KillSwitch.TunIfIndex, resolved to a LUID by the
	// Windows backend).
	CondTunInterface
	// CondProtocol matches the IP protocol number (Protocol).
	CondProtocol
	// CondLocalPort matches the local transport port (Port).
	CondLocalPort
	// CondRemotePort matches the remote transport port (Port).
	CondRemotePort
)

// KillSwitchCondition is one ANDed match condition of a rule. Only the
// field named by Kind is meaningful.
type KillSwitchCondition struct {
	Kind     KillSwitchConditionKind
	Prefix   netip.Prefix
	Protocol uint8
	Port     uint16
}

func (r KillSwitchRule) String() string {
	action := "block"
	if r.Permit {
		action = "permit"
	}
	family := "v4"
	if r.IPv6 {
		family = "v6"
	}
	return fmt.Sprintf("%s %s %s weight=%d conds=%d", r.Name, family, action, r.Weight, len(r.Conditions))
}

const (
	ksWeightEndpoint = 15
	ksWeightTun      = 14
	ksWeightLoopback = 13
	ksWeightInfra    = 12
	ksWeightResolver = 12
	ksWeightDNSBlock = 11
	ksWeightLAN      = 10
	ksWeightBlockAll = 0
	ksProtoTCP       = 6
	ksProtoUDP       = 17
	ksProtoICMPv6    = 58
)

// lanPrefixes4/lanPrefixes6 are the AllowLAN permit ranges. Multicast
// and the limited broadcast address are included so LAN discovery
// (mDNS/SSDP) keeps working; 100.64.0.0/10 is deliberately excluded.
var (
	lanPrefixes4 = []netip.Prefix{
		netip.MustParsePrefix("10.0.0.0/8"),
		netip.MustParsePrefix("172.16.0.0/12"),
		netip.MustParsePrefix("192.168.0.0/16"),
		netip.MustParsePrefix("169.254.0.0/16"),
		netip.MustParsePrefix("224.0.0.0/4"),
		netip.MustParsePrefix("255.255.255.255/32"),
	}
	lanPrefixes6 = []netip.Prefix{
		netip.MustParsePrefix("fe80::/10"),
		netip.MustParsePrefix("fc00::/7"),
		netip.MustParsePrefix("ff00::/8"),
	}
)

// fixedResolverPermits are the only public DNS servers reachable
// outside the tunnel while the DNS block is armed: the projection's
// direct-nameserver (223.5.5.5, 119.29.29.29 — DIRECT-matched
// domestic domains resolve through them on the physical interface)
// and default-nameserver (1.1.1.1, 8.8.8.8 bootstrap). Without this
// permit the weight-11 DNS block plugs Mihomo's own resolver egress
// and domestic DIRECT resolution dies with it. Port 53 only, never
// 853. Accepted cost: any app may also query these four resolvers
// directly; they are trusted public resolvers, the query exposure
// is the same class as direct-nameserver already has, and a
// poisoned answer for a foreign name cannot enter the fake-ip
// mapping — the connection still follows the domain rules.
// MagicDNS (100.100.100.100) is deliberately NOT permitted: it
// forwards public queries upstream, so permitting it would reopen
// a leak channel; tailnet peer IPs stay reachable, MagicDNS names
// do not resolve while connected (documented, pending product call).
var fixedResolverPermits = []netip.Addr{
	netip.MustParseAddr("223.5.5.5"),
	netip.MustParseAddr("119.29.29.29"),
	netip.MustParseAddr("1.1.1.1"),
	netip.MustParseAddr("8.8.8.8"),
}

func resolverPermitRules() []KillSwitchRule {
	var rules []KillSwitchRule
	for _, addr := range fixedResolverPermits {
		for _, proto := range []struct {
			name string
			num  uint8
		}{{"udp", ksProtoUDP}, {"tcp", ksProtoTCP}} {
			rules = append(rules, KillSwitchRule{
				Name:   fmt.Sprintf("permit-resolver-%s-%s53", addr, proto.name),
				Permit: true, Weight: ksWeightResolver,
				Conditions: []KillSwitchCondition{
					{Kind: CondRemotePrefix, Prefix: netip.PrefixFrom(addr, 32)},
					{Kind: CondProtocol, Protocol: proto.num},
					{Kind: CondRemotePort, Port: 53},
				},
			})
		}
	}
	return rules
}

// dnsBlockRules plugs DNS leaving outside the tunnel (53/853, both
// protocols, both families). DNS via the TUN, to loopback, or to a
// fixed permitted resolver already matched a higher permit.
func dnsBlockRules() []KillSwitchRule {
	var rules []KillSwitchRule
	for _, fam := range []struct {
		suffix string
		ipv6   bool
	}{{"v4", false}, {"v6", true}} {
		for _, proto := range []struct {
			name string
			num  uint8
		}{{"udp", ksProtoUDP}, {"tcp", ksProtoTCP}} {
			for _, port := range []uint16{53, 853} {
				rules = append(rules, KillSwitchRule{
					Name:   fmt.Sprintf("block-dns-%s%d-%s", proto.name, port, fam.suffix),
					IPv6:   fam.ipv6,
					Permit: false,
					Weight: ksWeightDNSBlock,
					Conditions: []KillSwitchCondition{
						{Kind: CondProtocol, Protocol: proto.num},
						{Kind: CondRemotePort, Port: port},
					},
				})
			}
		}
	}
	return rules
}

func tunAndLoopbackPermitRules() []KillSwitchRule {
	remote := func(p netip.Prefix) []KillSwitchCondition {
		return []KillSwitchCondition{{Kind: CondRemotePrefix, Prefix: p}}
	}
	return []KillSwitchRule{
		{Name: "permit-tun-v4", Permit: true, Weight: ksWeightTun,
			Conditions: []KillSwitchCondition{{Kind: CondTunInterface}}},
		{Name: "permit-tun-v6", IPv6: true, Permit: true, Weight: ksWeightTun,
			Conditions: []KillSwitchCondition{{Kind: CondTunInterface}}},
		// Loopback never leaves the machine. A system resolver
		// pointed at a local forwarder (e.g. another client's
		// 127.0.0.1:53) is therefore outside the DNS guard's
		// jurisdiction — documented behaviour, not a silent gap.
		{Name: "permit-loopback-v4", Permit: true, Weight: ksWeightLoopback,
			Conditions: remote(netip.MustParsePrefix("127.0.0.0/8"))},
		{Name: "permit-loopback-v6", IPv6: true, Permit: true, Weight: ksWeightLoopback,
			Conditions: remote(netip.MustParsePrefix("::1/128"))},
	}
}

// BuildDNSGuardRules returns the DNS leak guard plan:
// the DNS block plus the permits that must beat it (TUN, loopback,
// fixed resolvers), without the kill switch's block-all. It is
// armed for every connection regardless of the user's kill-switch
// toggle (only the ops WFP gate, FLYLINK_ALLOW_KILL_SWITCH=0,
// disarms it, together with the kill switch):
// with the physical adapter's DHCP DNS (the LAN gateway) still
// configured, Windows resolves in parallel on all interfaces and
// the gateway's answer — unreachable by TUN dns-hijack, which only
// sees packets routed into the TUN — wins the race and can be
// poisoned. Blocking DNS outside the tunnel leaves the TUN fake-ip
// path as the only system resolver that can answer. It performs
// no I/O and fails closed without a TUN interface to permit.
func BuildDNSGuardRules(ks KillSwitch) ([]KillSwitchRule, error) {
	if ks.TunIfIndex <= 0 {
		return nil, errors.New("nettx: DNS guard requires the TUN interface index (TunIfIndex) to permit tunnel DNS")
	}
	rules := tunAndLoopbackPermitRules()
	rules = append(rules, resolverPermitRules()...)
	rules = append(rules, dnsBlockRules()...)
	if err := validateDNSGuardRules(rules); err != nil {
		return nil, err
	}
	return rules, nil
}

func validateDNSGuardRules(rules []KillSwitchRule) error {
	names := map[string]bool{}
	var tun4, tun6 bool
	blocks := 0
	for _, r := range rules {
		if r.Name == "" || names[r.Name] {
			return fmt.Errorf("nettx: DNS guard rule name %q is empty or duplicated", r.Name)
		}
		names[r.Name] = true
		if r.Weight > 15 {
			return fmt.Errorf("nettx: DNS guard rule %s weight %d outside UINT8 range 0-15", r.Name, r.Weight)
		}
		if !r.Permit && len(r.Conditions) == 0 {
			return fmt.Errorf("nettx: DNS guard must not contain a block-all (%s); that is the kill switch", r.Name)
		}
		if !r.Permit {
			blocks++
			if r.Weight != ksWeightDNSBlock {
				return fmt.Errorf("nettx: DNS guard block %s must have weight %d", r.Name, ksWeightDNSBlock)
			}
		}
		for _, c := range r.Conditions {
			if c.Kind == CondTunInterface && r.Permit {
				if r.IPv6 {
					tun6 = true
				} else {
					tun4 = true
				}
			}
			if c.Kind == CondRemotePrefix &&
				(!c.Prefix.IsValid() || c.Prefix != c.Prefix.Masked() ||
					c.Prefix.Addr().Is6() != r.IPv6) {
				return fmt.Errorf("nettx: DNS guard rule %s remote prefix %s invalid for its layer", r.Name, c.Prefix)
			}
		}
	}
	if !tun4 || !tun6 {
		return errors.New("nettx: DNS guard plan must permit the TUN interface in both families")
	}
	if blocks != 8 {
		return fmt.Errorf("nettx: DNS guard plan needs 8 DNS blocks (53/853 x udp/tcp x v4/v6), got %d", blocks)
	}
	return nil
}

// BuildKillSwitchRules validates ks and returns the complete rule
// plan. It performs no I/O. A plan that cannot protect the tunnel
// (no TUN interface to permit, a loopback/multicast endpoint) is an
// error here so EnableKillSwitch fails closed and Apply rolls back
// instead of installing a half-open switch.
func BuildKillSwitchRules(ks KillSwitch) ([]KillSwitchRule, error) {
	if !ks.Enabled {
		return nil, errors.New("nettx: kill switch rules requested for a disabled kill switch")
	}
	ep := ks.AllowEndpoint
	if !ep.IsValid() || ep.IsUnspecified() || ep.IsLoopback() || ep.IsMulticast() {
		return nil, fmt.Errorf("nettx: kill switch endpoint %s is not a usable tunnel endpoint", ep)
	}
	if ks.TunIfIndex <= 0 {
		return nil, errors.New("nettx: kill switch requires the TUN interface index (TunIfIndex) to permit tunnel traffic")
	}

	remote := func(p netip.Prefix) []KillSwitchCondition {
		return []KillSwitchCondition{{Kind: CondRemotePrefix, Prefix: p}}
	}
	hostBits := 32
	if ep.Is6() {
		hostBits = 128
	}

	rules := []KillSwitchRule{
		// The endpoint itself, host route only: the encrypted tunnel
		// traffic on the physical interface. Nothing broader is ever
		// permitted to a public address.
		{Name: "permit-endpoint", IPv6: ep.Is6(), Permit: true, Weight: ksWeightEndpoint,
			Conditions: remote(netip.PrefixFrom(ep, hostBits))},
		// Everything the routing table already sent into the TUN.
		// Both families: a family the TUN does not carry simply never
		// matches, and the block-all below still covers it.
		{Name: "permit-tun-v4", Permit: true, Weight: ksWeightTun,
			Conditions: []KillSwitchCondition{{Kind: CondTunInterface}}},
		{Name: "permit-tun-v6", IPv6: true, Permit: true, Weight: ksWeightTun,
			Conditions: []KillSwitchCondition{{Kind: CondTunInterface}}},
		// Loopback never leaves the machine.
		{Name: "permit-loopback-v4", Permit: true, Weight: ksWeightLoopback,
			Conditions: remote(netip.MustParsePrefix("127.0.0.0/8"))},
		{Name: "permit-loopback-v6", IPv6: true, Permit: true, Weight: ksWeightLoopback,
			Conditions: remote(netip.MustParsePrefix("::1/128"))},
		// DHCP lease maintenance on the physical interface. Ports
		// only (renewal is unicast to the server, rebinding is
		// broadcast); without this the lease expires mid-tunnel and
		// the endpoint bypass route dies with it.
		{Name: "permit-dhcp-v4", Permit: true, Weight: ksWeightInfra,
			Conditions: []KillSwitchCondition{
				{Kind: CondProtocol, Protocol: ksProtoUDP},
				{Kind: CondLocalPort, Port: 68},
				{Kind: CondRemotePort, Port: 67},
			}},
		{Name: "permit-dhcp-v6", IPv6: true, Permit: true, Weight: ksWeightInfra,
			Conditions: []KillSwitchCondition{
				{Kind: CondProtocol, Protocol: ksProtoUDP},
				{Kind: CondLocalPort, Port: 546},
				{Kind: CondRemotePort, Port: 547},
			}},
		// IPv6 neighbour discovery / router solicitation to link-local
		// and solicited-node multicast. Kernel-generated NDP may not
		// pass ALE authorisation at all; permitting it explicitly is
		// belt-and-braces so a v6 endpoint stays reachable.
		{Name: "permit-ndp-linklocal", IPv6: true, Permit: true, Weight: ksWeightInfra,
			Conditions: []KillSwitchCondition{
				{Kind: CondProtocol, Protocol: ksProtoICMPv6},
				{Kind: CondRemotePrefix, Prefix: netip.MustParsePrefix("fe80::/10")},
			}},
		{Name: "permit-ndp-multicast", IPv6: true, Permit: true, Weight: ksWeightInfra,
			Conditions: []KillSwitchCondition{
				{Kind: CondProtocol, Protocol: ksProtoICMPv6},
				{Kind: CondRemotePrefix, Prefix: netip.MustParsePrefix("ff02::/16")},
			}},
	}

	// Fixed-resolver permits must beat the DNS block or Mihomo's
	// own direct-nameserver egress dies (see fixedResolverPermits).
	rules = append(rules, resolverPermitRules()...)
	// DNS outside the tunnel (see the weight table above). 853 is
	// DNS-over-TLS; plain DNS on other ports and DoH over 443 cannot
	// be distinguished here and remain subject to block-all/LAN.
	rules = append(rules, dnsBlockRules()...)

	if ks.AllowLAN {
		for _, p := range lanPrefixes4 {
			rules = append(rules, KillSwitchRule{
				Name: "permit-lan-" + p.String(), Permit: true,
				Weight: ksWeightLAN, Conditions: remote(p)})
		}
		for _, p := range lanPrefixes6 {
			rules = append(rules, KillSwitchRule{
				Name: "permit-lan-" + p.String(), IPv6: true, Permit: true,
				Weight: ksWeightLAN, Conditions: remote(p)})
		}
	}

	// Fail closed, both families, no conditions.
	rules = append(rules,
		KillSwitchRule{Name: "block-all-v4", Weight: ksWeightBlockAll},
		KillSwitchRule{Name: "block-all-v6", IPv6: true, Weight: ksWeightBlockAll},
	)

	if err := ValidateKillSwitchRules(rules, ks); err != nil {
		return nil, err
	}
	return rules, nil
}

// ValidateKillSwitchRules checks the structural invariants of a rule
// plan: unique names, weights in the UINT8 range, condition families
// matching their layer, exactly one unconditional block-all per
// family at the lowest weight, and the endpoint/TUN permits present
// above every block. It performs no I/O.
func ValidateKillSwitchRules(rules []KillSwitchRule, ks KillSwitch) error {
	if len(rules) == 0 {
		return errors.New("nettx: kill switch rule plan is empty")
	}
	names := map[string]bool{}
	blockAll := map[bool]int{}
	var endpointPermit, tunPermit4, tunPermit6 bool
	for _, r := range rules {
		if r.Name == "" || names[r.Name] {
			return fmt.Errorf("nettx: kill switch rule name %q is empty or duplicated", r.Name)
		}
		names[r.Name] = true
		if r.Weight > 15 {
			return fmt.Errorf("nettx: kill switch rule %s weight %d outside UINT8 range 0-15", r.Name, r.Weight)
		}
		for _, c := range r.Conditions {
			switch c.Kind {
			case CondRemotePrefix:
				if !c.Prefix.IsValid() || c.Prefix != c.Prefix.Masked() {
					return fmt.Errorf("nettx: kill switch rule %s remote prefix %s is not masked", r.Name, c.Prefix)
				}
				if c.Prefix.Addr().Is6() != r.IPv6 {
					return fmt.Errorf("nettx: kill switch rule %s prefix %s family does not match its layer", r.Name, c.Prefix)
				}
			case CondTunInterface:
				if r.Permit && !r.IPv6 {
					tunPermit4 = true
				}
				if r.Permit && r.IPv6 {
					tunPermit6 = true
				}
			case CondProtocol:
				if c.Protocol == 0 {
					return fmt.Errorf("nettx: kill switch rule %s has protocol 0", r.Name)
				}
			case CondLocalPort, CondRemotePort:
				if c.Port == 0 {
					return fmt.Errorf("nettx: kill switch rule %s has port 0", r.Name)
				}
			default:
				return fmt.Errorf("nettx: kill switch rule %s has unknown condition kind %d", r.Name, c.Kind)
			}
		}
		if !r.Permit && len(r.Conditions) == 0 {
			blockAll[r.IPv6]++
			if r.Weight != ksWeightBlockAll {
				return fmt.Errorf("nettx: kill switch block-all %s must have weight %d", r.Name, ksWeightBlockAll)
			}
		}
		if r.Permit && r.Weight == ksWeightEndpoint {
			for _, c := range r.Conditions {
				if c.Kind == CondRemotePrefix && c.Prefix.Addr() == ks.AllowEndpoint &&
					((ks.AllowEndpoint.Is4() && c.Prefix.Bits() == 32) ||
						(ks.AllowEndpoint.Is6() && c.Prefix.Bits() == 128)) {
					endpointPermit = true
				}
			}
		}
	}
	if blockAll[false] != 1 || blockAll[true] != 1 {
		return fmt.Errorf("nettx: kill switch plan needs exactly one block-all per family, got v4=%d v6=%d",
			blockAll[false], blockAll[true])
	}
	if !endpointPermit {
		return errors.New("nettx: kill switch plan has no highest-weight endpoint host permit")
	}
	if !tunPermit4 || !tunPermit6 {
		return errors.New("nettx: kill switch plan must permit the TUN interface in both families")
	}
	return nil
}
