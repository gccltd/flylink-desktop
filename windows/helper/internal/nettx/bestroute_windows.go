//go:build windows

package nettx

import (
	"encoding/binary"
	"fmt"
	"net/netip"
	"unsafe"
)

var procGetBestRoute2 = iphlpapi.NewProc("GetBestRoute2")

func addrFromSockaddr(sa sockaddrInet) (netip.Addr, bool) {
	family := binary.LittleEndian.Uint16(sa[0:2])
	switch family {
	case afInet:
		return netip.AddrFrom4([4]byte(sa[4:8])), true
	case afInet6:
		return netip.AddrFrom16([16]byte(sa[8:24])), true
	}
	return netip.Addr{}, false
}

// BestRoute returns the current best route to endpoint (next hop and
// interface index) via GetBestRoute2. The engine session calls it
// before applying the transaction so the bypass host route pins the
// endpoint to the original gateway, and again after a network change
// or wake to detect a moved gateway. A directly-connected endpoint
// (next hop unspecified) returns the endpoint itself as gateway with
// the egress interface.
func BestRoute(endpoint netip.Addr) (gateway netip.Addr, ifIndex int, err error) {
	dst := sockaddrFromAddr(endpoint)
	var row mibIPForwardRow2
	var bestSource sockaddrInet
	// GetBestRoute2(InterfaceLuid=NULL, InterfaceIndex=0,
	// SourceAddress=NULL, DestinationAddress, AddressSortOptions=0,
	// BestRoute, BestSourceAddress)
	r, _, _ := procGetBestRoute2.Call(
		0, 0, 0,
		uintptr(unsafe.Pointer(&dst)),
		0,
		uintptr(unsafe.Pointer(&row)),
		uintptr(unsafe.Pointer(&bestSource)),
	)
	if r != errorSuccess {
		return netip.Addr{}, 0, winErr("GetBestRoute2", r)
	}
	ifIndex = int(row.InterfaceIndex)
	nextHop, ok := addrFromSockaddr(row.NextHop)
	if !ok || nextHop.IsUnspecified() {
		// On-link endpoint: pin via the egress interface itself.
		return endpoint, ifIndex, nil
	}
	if ifIndex <= 0 {
		return netip.Addr{}, 0, fmt.Errorf("nettx: best route to %s has no interface", endpoint)
	}
	return nextHop, ifIndex, nil
}
