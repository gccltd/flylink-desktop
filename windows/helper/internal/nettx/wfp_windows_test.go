//go:build windows && amd64

package nettx

import (
	"net/netip"
	"testing"
	"unsafe"
)

// Struct layouts must match fwpmtypes.h (64-bit) exactly; a drift
// here corrupts WFP calls instead of failing loudly.
func TestWFPStructSizes(t *testing.T) {
	cases := []struct {
		name string
		got  uintptr
		want uintptr
	}{
		{"fwpmDisplayData", unsafe.Sizeof(fwpmDisplayData{}), 16},
		{"fwpByteBlob", unsafe.Sizeof(fwpByteBlob{}), 16},
		{"fwpValue", unsafe.Sizeof(fwpValue{}), 16},
		{"fwpmSession", unsafe.Sizeof(fwpmSession{}), 72},
		{"fwpmProvider", unsafe.Sizeof(fwpmProvider{}), 64},
		{"fwpmSubLayer", unsafe.Sizeof(fwpmSubLayer{}), 72},
		{"fwpmAction", unsafe.Sizeof(fwpmAction{}), 24},
		{"fwpmFilterCondition", unsafe.Sizeof(fwpmFilterCondition{}), 40},
		{"fwpmFilter", unsafe.Sizeof(fwpmFilter{}), 200},
		{"fwpV4AddrAndMask", unsafe.Sizeof(fwpV4AddrAndMask{}), 8},
		{"fwpV6AddrAndMask", unsafe.Sizeof(fwpV6AddrAndMask{}), 17},
	}
	for _, c := range cases {
		if c.got != c.want {
			t.Errorf("%s size = %d, want %d", c.name, c.got, c.want)
		}
	}
	// Spot-check field offsets that padding mistakes would move.
	if got := unsafe.Offsetof(fwpmFilter{}.Weight); got != 96 {
		t.Errorf("fwpmFilter.Weight offset = %d, want 96", got)
	}
	if got := unsafe.Offsetof(fwpmFilter{}.Action); got != 128 {
		t.Errorf("fwpmFilter.Action offset = %d, want 128", got)
	}
	if got := unsafe.Offsetof(fwpmFilter{}.FilterID); got != 176 {
		t.Errorf("fwpmFilter.FilterID offset = %d, want 176", got)
	}
	if got := unsafe.Offsetof(fwpmSubLayer{}.Weight); got != 64 {
		t.Errorf("fwpmSubLayer.Weight offset = %d, want 64", got)
	}
}

// Rule -> FWPM_FILTER0 translation is pure (no engine call), so it is
// unit-tested here; installing the filters is probe evidence only.
func TestBuildWFPFilterTranslation(t *testing.T) {
	rules, err := BuildKillSwitchRules(KillSwitch{Enabled: true,
		AllowEndpoint: netip.MustParseAddr("203.0.113.10"),
		AllowLAN:      true, TunIfIndex: 42})
	if err != nil {
		t.Fatal(err)
	}
	const tunLUID = 0x0600000000000042
	byName := map[string]*wfpFilterBuild{}
	for _, r := range rules {
		b, err := buildWFPFilter(r, tunLUID)
		if err != nil {
			t.Fatalf("%s: %v", r.Name, err)
		}
		byName[r.Name] = b
		if b.filter.SubLayerKey != killSwitchSubLayerGUID {
			t.Errorf("%s sublayer mismatch", r.Name)
		}
		if b.filter.ProviderKey == nil || *b.filter.ProviderKey != killSwitchProviderGUID {
			t.Errorf("%s provider mismatch", r.Name)
		}
		if b.filter.Flags&fwpmFilterFlagClearActionRight == 0 {
			t.Errorf("%s missing CLEAR_ACTION_RIGHT", r.Name)
		}
		wantLayer := layerALEAuthConnectV4
		if r.IPv6 {
			wantLayer = layerALEAuthConnectV6
		}
		if b.filter.LayerKey != wantLayer {
			t.Errorf("%s layer mismatch", r.Name)
		}
		if b.filter.Weight.Type != fwpUint8 || b.filter.Weight.Value != uint64(r.Weight) {
			t.Errorf("%s weight = %+v, want UINT8 %d", r.Name, b.filter.Weight, r.Weight)
		}
		if int(b.filter.NumFilterConditions) != len(r.Conditions) {
			t.Errorf("%s conditions = %d, want %d", r.Name,
				b.filter.NumFilterConditions, len(r.Conditions))
		}
	}

	ep := byName["permit-endpoint"]
	if ep.filter.Action.Type != fwpActionPermit {
		t.Fatalf("endpoint action = %#x, want permit", ep.filter.Action.Type)
	}
	if len(ep.v4) != 1 || ep.v4[0].Addr != 0xcb00710a || ep.v4[0].Mask != 0xffffffff {
		t.Fatalf("endpoint v4 mask = %+v, want 203.0.113.10/32 host-order", ep.v4)
	}
	if ep.conds[0].FieldKey != condIPRemoteAddress ||
		ep.conds[0].Value.Type != fwpV4AddrMask {
		t.Fatalf("endpoint condition = %+v", ep.conds[0])
	}

	tun := byName["permit-tun-v6"]
	if tun.conds[0].FieldKey != condIPLocalInterface ||
		tun.conds[0].Value.Type != fwpUint64 ||
		// FWP_UINT64 union holds a pointer to the LUID, not the value.
	tun.conds[0].Value.Value != uint64(uintptr(unsafe.Pointer(&tun.tunLUID))) || tun.tunLUID != tunLUID {
		t.Fatalf("tun condition = %+v", tun.conds[0])
	}

	dhcp := byName["permit-dhcp-v4"]
	if len(dhcp.conds) != 3 ||
		dhcp.conds[0].Value.Value != ksProtoUDP ||
		dhcp.conds[1].FieldKey != condIPLocalPort || dhcp.conds[1].Value.Value != 68 ||
		dhcp.conds[2].FieldKey != condIPRemotePort || dhcp.conds[2].Value.Value != 67 {
		t.Fatalf("dhcp conditions = %+v", dhcp.conds)
	}

	block := byName["block-all-v4"]
	if block.filter.Action.Type != fwpActionBlock ||
		block.filter.NumFilterConditions != 0 ||
		block.filter.FilterCondition != nil {
		t.Fatalf("block-all filter = %+v", block.filter)
	}

	lan := byName["permit-lan-172.16.0.0/12"]
	if len(lan.v4) != 1 || lan.v4[0].Addr != 0xac100000 || lan.v4[0].Mask != 0xfff00000 {
		t.Fatalf("lan /12 mask = %+v", lan.v4)
	}
	ndp := byName["permit-ndp-multicast"]
	if len(ndp.v6) != 1 || ndp.v6[0].PrefixLength != 16 ||
		ndp.v6[0].Addr[0] != 0xff || ndp.v6[0].Addr[1] != 0x02 {
		t.Fatalf("ndp v6 mask = %+v", ndp.v6)
	}
}
