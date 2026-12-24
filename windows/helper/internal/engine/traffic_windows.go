//go:build windows

package engine

import (
	"syscall"
	"unsafe"
)

// MIB_IF_ROW2 prefix up to InOctets/OutOctets (iphlpapi).
type mibIfRow2 struct {
	InterfaceLuid uint64
	InterfaceIndex uint32
	InterfaceGuid [16]byte
	Alias         [257]uint16
	Description   [257]uint16
	PhysicalAddressLength uint32
	PhysicalAddress [32]byte
	PermanentPhysicalAddress [32]byte
	Mtu           uint32
	Type          uint32
	TunnelType    uint32
	MediaType     uint32
	PhysicalMediumType uint32
	AccessType    uint32
	DirectionType uint32
	InterfaceAndOperStatusFlags uint8
	_             [3]byte
	OperStatus    uint32
	AdminStatus   uint32
	MediaConnectState uint32
	NetworkGuid   [16]byte
	ConnectionType uint32
	TransmitLinkSpeed uint64
	ReceiveLinkSpeed  uint64
	InOctets      uint64
	InUcastPkts   uint64
	InNUcastPkts  uint64
	InDiscards    uint64
	InErrors      uint64
	InUnknownProtos uint64
	InUcastOctets uint64
	InMulticastOctets uint64
	InBroadcastOctets uint64
	OutOctets     uint64
}

// TrafficCounters returns real TUN interface octet counters.
func TrafficCounters(ifIndex int) (rx, tx uint64, ok bool) {
	if ifIndex <= 0 {
		return 0, 0, false
	}
	dll := syscall.NewLazyDLL("iphlpapi.dll")
	proc := dll.NewProc("GetIfEntry2")
	row := mibIfRow2{InterfaceIndex: uint32(ifIndex)}
	r, _, _ := proc.Call(uintptr(unsafe.Pointer(&row)))
	if r != 0 {
		return 0, 0, false
	}
	return row.InOctets, row.OutOctets, true
}
