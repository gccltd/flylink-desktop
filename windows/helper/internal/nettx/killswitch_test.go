package nettx

import (
	"net/netip"
	"strings"
	"testing"
)

func ksTestSwitch() KillSwitch {
	return KillSwitch{Enabled: true,
		AllowEndpoint: netip.MustParseAddr("203.0.113.10"),
		AllowLAN:      true, TunIfIndex: 42}
}

func ruleByName(t *testing.T, rules []KillSwitchRule, name string) KillSwitchRule {
	t.Helper()
	for _, r := range rules {
		if r.Name == name {
			return r
		}
	}
	t.Fatalf("rule %q not in plan %v", name, rules)
	return KillSwitchRule{}
}

func TestBuildKillSwitchRulesShape(t *testing.T) {
	rules, err := BuildKillSwitchRules(ksTestSwitch())
	if err != nil {
		t.Fatal(err)
	}
	// endpoint1 + tun2 + loopback2 + dhcp2 + ndp2 + resolver8 +
	// dns8 + lan9 + block2
	if len(rules) != 36 {
		t.Fatalf("rules = %d, want 36: %v", len(rules), rules)
	}
	ep := ruleByName(t, rules, "permit-endpoint")
	if !ep.Permit || ep.IPv6 || ep.Weight != ksWeightEndpoint ||
		len(ep.Conditions) != 1 ||
		ep.Conditions[0].Prefix.String() != "203.0.113.10/32" {
		t.Fatalf("endpoint rule = %+v", ep)
	}
	for _, name := range []string{"block-all-v4", "block-all-v6"} {
		r := ruleByName(t, rules, name)
		if r.Permit || r.Weight != 0 || len(r.Conditions) != 0 {
			t.Fatalf("%s = %+v, want unconditional lowest-weight block", name, r)
		}
	}
	// DNS block sits below TUN/loopback/endpoint permits and above
	// the LAN permit, so LAN DNS is plugged but tunnel DNS is not.
	dns := ruleByName(t, rules, "block-dns-udp53-v4")
	if dns.Permit || dns.Weight != ksWeightDNSBlock {
		t.Fatalf("dns rule = %+v", dns)
	}
	if !(ksWeightEndpoint > ksWeightTun && ksWeightTun > ksWeightLoopback &&
		ksWeightLoopback > ksWeightDNSBlock && ksWeightDNSBlock > ksWeightLAN &&
		ksWeightLAN > ksWeightBlockAll) {
		t.Fatal("weight ordering invariant broken")
	}
	// No public permit broader than the endpoint host route: every
	// remote-prefix permit is loopback, LAN, NDP or the endpoint /32.
	for _, r := range rules {
		if !r.Permit {
			continue
		}
		for _, c := range r.Conditions {
			if c.Kind != CondRemotePrefix {
				continue
			}
			p := c.Prefix
			if p.Addr().IsPrivate() || p.Addr().IsLoopback() ||
				p.Addr().IsLinkLocalUnicast() || p.Addr().IsMulticast() ||
				p.String() == "203.0.113.10/32" || p.String() == "255.255.255.255/32" ||
				isFixedResolverPermit(r, p) {
				continue
			}
			t.Errorf("rule %s permits unexpected public prefix %s", r.Name, p)
		}
	}
	// 100.64/10 (CGNAT/overlay) is not LAN.
	for _, r := range rules {
		if strings.Contains(r.Name, "100.64") {
			t.Errorf("CGNAT must not be permitted as LAN: %s", r.Name)
		}
	}
}

func TestBuildKillSwitchRulesNoLANAndIPv6Endpoint(t *testing.T) {
	ks := KillSwitch{Enabled: true,
		AllowEndpoint: netip.MustParseAddr("2001:db8::10"),
		AllowLAN:      false, TunIfIndex: 42}
	rules, err := BuildKillSwitchRules(ks)
	if err != nil {
		t.Fatal(err)
	}
	if len(rules) != 27 {
		t.Fatalf("rules = %d, want 27 without LAN", len(rules))
	}
	ep := ruleByName(t, rules, "permit-endpoint")
	if !ep.IPv6 || ep.Conditions[0].Prefix.String() != "2001:db8::10/128" {
		t.Fatalf("v6 endpoint rule = %+v", ep)
	}
	for _, r := range rules {
		if strings.HasPrefix(r.Name, "permit-lan-") {
			t.Errorf("LAN rule present with AllowLAN=false: %s", r.Name)
		}
	}
	// Block-all still covers both families (no v4 leak around a v6
	// endpoint, and vice versa).
	ruleByName(t, rules, "block-all-v4")
	ruleByName(t, rules, "block-all-v6")
}

func TestBuildKillSwitchRulesRejectsUnsafe(t *testing.T) {
	cases := map[string]func(*KillSwitch){
		"disabled":       func(ks *KillSwitch) { ks.Enabled = false },
		"no tun index":   func(ks *KillSwitch) { ks.TunIfIndex = 0 },
		"negative tun":   func(ks *KillSwitch) { ks.TunIfIndex = -1 },
		"loopback ep":    func(ks *KillSwitch) { ks.AllowEndpoint = netip.MustParseAddr("127.0.0.1") },
		"multicast ep":   func(ks *KillSwitch) { ks.AllowEndpoint = netip.MustParseAddr("224.0.0.1") },
		"unspecified ep": func(ks *KillSwitch) { ks.AllowEndpoint = netip.MustParseAddr("0.0.0.0") },
		"invalid ep":     func(ks *KillSwitch) { ks.AllowEndpoint = netip.Addr{} },
	}
	for name, mutate := range cases {
		ks := ksTestSwitch()
		mutate(&ks)
		if _, err := BuildKillSwitchRules(ks); err == nil {
			t.Errorf("%s: BuildKillSwitchRules succeeded, want error", name)
		}
	}
}

func TestValidateKillSwitchRulesRejectsBrokenPlans(t *testing.T) {
	ks := ksTestSwitch()
	good, err := BuildKillSwitchRules(ks)
	if err != nil {
		t.Fatal(err)
	}
	clone := func() []KillSwitchRule {
		out := make([]KillSwitchRule, len(good))
		copy(out, good)
		return out
	}
	cases := map[string]func([]KillSwitchRule) []KillSwitchRule{
		"empty": func(r []KillSwitchRule) []KillSwitchRule { return nil },
		"missing block-all v6": func(r []KillSwitchRule) []KillSwitchRule {
			return r[:len(r)-1]
		},
		"duplicate name": func(r []KillSwitchRule) []KillSwitchRule {
			r[1].Name = r[0].Name
			return r
		},
		"weight out of range": func(r []KillSwitchRule) []KillSwitchRule {
			r[0].Weight = 16
			return r
		},
		"endpoint permit demoted": func(r []KillSwitchRule) []KillSwitchRule {
			r[0].Weight = ksWeightLAN
			return r
		},
		"family mismatch": func(r []KillSwitchRule) []KillSwitchRule {
			r[0].IPv6 = true
			return r
		},
	}
	for name, mutate := range cases {
		if err := ValidateKillSwitchRules(mutate(clone()), ks); err == nil {
			t.Errorf("%s: ValidateKillSwitchRules succeeded, want error", name)
		}
	}
}

func TestBuildPlanCarriesTunIndexIntoKillSwitch(t *testing.T) {
	p := testPlan()
	if p.KillSwitch.TunIfIndex != 42 {
		t.Fatalf("TunIfIndex = %d, want 42", p.KillSwitch.TunIfIndex)
	}
	if _, err := BuildKillSwitchRules(p.KillSwitch); err != nil {
		t.Fatalf("standard plan kill switch should build: %v", err)
	}
	// A journal from a build without TunIfIndex still validates for
	// Recover (the switch was never enabled by that build), but
	// enabling it fails closed at rule construction.
	p.KillSwitch.TunIfIndex = 0
	if err := p.Validate(); err != nil {
		t.Fatalf("legacy plan should still validate for recover: %v", err)
	}
	if _, err := BuildKillSwitchRules(p.KillSwitch); err == nil {
		t.Fatal("enabling without TUN index must fail closed")
	}
}

func isFixedResolverPermit(r KillSwitchRule, p netip.Prefix) bool {
	if p.Bits() != 32 || r.Weight != ksWeightResolver {
		return false
	}
	for _, addr := range fixedResolverPermits {
		if p.Addr() == addr {
			// Port 53 only, never 853.
			for _, c := range r.Conditions {
				if c.Kind == CondRemotePort && c.Port == 53 {
					return true
				}
			}
			return false
		}
	}
	return false
}

// The DNS block must not plug Mihomo's own resolver egress: every
// fixed resolver (direct-nameserver + default-nameserver) gets a
// UDP+TCP 53 permit above the block weight, in both the full kill
// switch and the always-on DNS guard. MagicDNS is not permitted.
func TestResolverPermitsBeatDNSBlock(t *testing.T) {
	plans := map[string][]KillSwitchRule{}
	ksRules, err := BuildKillSwitchRules(ksTestSwitch())
	if err != nil {
		t.Fatal(err)
	}
	plans["killswitch"] = ksRules
	guard, err := BuildDNSGuardRules(KillSwitch{TunIfIndex: 42})
	if err != nil {
		t.Fatal(err)
	}
	plans["dnsguard"] = guard
	for name, rules := range plans {
		for _, addr := range []string{"223.5.5.5", "119.29.29.29", "1.1.1.1", "8.8.8.8"} {
			for _, proto := range []string{"udp", "tcp"} {
				r := ruleByName(t, rules, "permit-resolver-"+addr+"-"+proto+"53")
				if !r.Permit || r.Weight <= ksWeightDNSBlock {
					t.Fatalf("%s %s permit = %+v, must beat DNS block weight", name, addr, r)
				}
			}
		}
		for _, r := range rules {
			for _, c := range r.Conditions {
				if c.Kind == CondRemotePrefix &&
					c.Prefix.Addr().String() == "100.100.100.100" {
					t.Fatalf("%s permits MagicDNS (%s); decided against", name, r.Name)
				}
				if r.Permit && c.Kind == CondRemotePort && c.Port == 853 {
					t.Fatalf("%s permits 853 (%s); resolver permit is 53 only", name, r.Name)
				}
			}
		}
		// Loopback resolver stays outside the guard (documented).
		lb := ruleByName(t, rules, "permit-loopback-v4")
		if lb.Weight <= ksWeightDNSBlock {
			t.Fatalf("%s loopback permit must beat DNS block", name)
		}
	}
}

// DNS guard: no block-all, TUN permitted both families, exactly the
// 8 DNS blocks; fails closed without a TUN index.
func TestBuildDNSGuardRulesShape(t *testing.T) {
	rules, err := BuildDNSGuardRules(KillSwitch{TunIfIndex: 42})
	if err != nil {
		t.Fatal(err)
	}
	// tun2 + loopback2 + resolver8 + dns8
	if len(rules) != 20 {
		t.Fatalf("rules = %d, want 20: %v", len(rules), rules)
	}
	for _, r := range rules {
		if !r.Permit && len(r.Conditions) == 0 {
			t.Fatalf("DNS guard contains block-all %s", r.Name)
		}
	}
	if _, err := BuildDNSGuardRules(KillSwitch{}); err == nil {
		t.Fatal("DNS guard without TUN index must fail closed")
	}
}
