//go:build windows

package nettx

import (
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"net/netip"
	"strconv"
	"syscall"
	"time"
	"unsafe"
)

// WindowsBackend is the real Backend: routes via the IP Helper API
// (CreateIpForwardEntry2 / DeleteIpForwardEntry2), DNS via
// GetInterfaceDnsSettings / SetInterfaceDnsSettings, and the kill
// switch via WFP dynamic-session filters (wfp_windows.go; Windows
// Firewall block rules cannot express "block all except endpoint",
// because block wins over allow there).
type WindowsBackend struct {
	// Log receives operational lines (DNS step outcome) for
	// service.log; nil discards. Never carries config content.
	Log func(string)
}

func (b WindowsBackend) logf(format string, args ...any) {
	if b.Log != nil {
		b.Log(fmt.Sprintf(format, args...))
	}
}

var (
	iphlpapi = syscall.NewLazyDLL("iphlpapi.dll")

	procInitializeIpForwardEntry = iphlpapi.NewProc("InitializeIpForwardEntry")
	procCreateIpForwardEntry2    = iphlpapi.NewProc("CreateIpForwardEntry2")
	procDeleteIpForwardEntry2    = iphlpapi.NewProc("DeleteIpForwardEntry2")
	procGetIpForwardEntry2       = iphlpapi.NewProc("GetIpForwardEntry2")
	procConvertIndexToLuid       = iphlpapi.NewProc("ConvertInterfaceIndexToLuid")
	procConvertLuidToGuid        = iphlpapi.NewProc("ConvertInterfaceLuidToGuid")
	procConvertLuidToIndex       = iphlpapi.NewProc("ConvertInterfaceLuidToIndex")
	procGetInterfaceDnsSettings  = iphlpapi.NewProc("GetInterfaceDnsSettings")
	procSetInterfaceDnsSettings  = iphlpapi.NewProc("SetInterfaceDnsSettings")
	procFreeInterfaceDnsSettings = iphlpapi.NewProc("FreeInterfaceDnsSettings")
)

const (
	afInet  = 2
	afInet6 = 23

	errorSuccess             = 0
	errorNotFound            = 1168
	errorObjectAlreadyExists = 5010

	mibIPProtoNetMgmt = 3

	dnsInterfaceSettingsVersion1 = 1
	dnsSettingNameServer         = 0x0002
)

// sockaddrInet mirrors SOCKADDR_INET (28 bytes): SOCKADDR_IN stores the
// IPv4 address at offset 4, SOCKADDR_IN6 stores the IPv6 address at
// offset 8 with the scope id at offset 24.
type sockaddrInet [28]byte

func sockaddrFromAddr(addr netip.Addr) sockaddrInet {
	var sa sockaddrInet
	if addr.Is4() {
		binary.LittleEndian.PutUint16(sa[0:2], afInet)
		b4 := addr.As4()
		copy(sa[4:8], b4[:])
	} else {
		binary.LittleEndian.PutUint16(sa[0:2], afInet6)
		b16 := addr.As16()
		copy(sa[8:24], b16[:])
		if zone, err := strconv.ParseUint(addr.Zone(), 10, 32); err == nil {
			binary.LittleEndian.PutUint32(sa[24:28], uint32(zone))
		}
	}
	return sa
}

type ipAddressPrefix struct {
	Prefix       sockaddrInet
	PrefixLength uint8
	_            [3]byte
}

// mibIPForwardRow2 mirrors MIB_IPFORWARD_ROW2 (netioapi.h).
type mibIPForwardRow2 struct {
	InterfaceLuid     uint64
	InterfaceIndex    uint32
	DestinationPrefix ipAddressPrefix
	NextHop           sockaddrInet
	SitePrefixLength  uint8
	ValidLifetime     uint32
	PreferredLifetime uint32
	Metric            uint32
	Protocol          uint32
	Loopback          uint8
	AutoconfigureAddr uint8
	Publish           uint8
	Immortal          uint8
	Age               uint32
	Origin            uint32
}

func forwardRow(r Route) mibIPForwardRow2 {
	var row mibIPForwardRow2
	procInitializeIpForwardEntry.Call(uintptr(unsafe.Pointer(&row)))
	row.InterfaceIndex = uint32(r.IfIndex)
	row.DestinationPrefix = ipAddressPrefix{
		Prefix:       sockaddrFromAddr(r.Dst.Addr()),
		PrefixLength: uint8(r.Dst.Bits()),
	}
	row.NextHop = sockaddrFromAddr(r.Gateway)
	row.Metric = uint32(r.Metric)
	row.Protocol = mibIPProtoNetMgmt
	return row
}

func winErr(op string, code uintptr) error {
	return fmt.Errorf("nettx: %s failed: %w", op, syscall.Errno(code))
}

// AddRoute installs one route. An identical existing route is success
// (retry-safety for rollback/recovery replay).
func (WindowsBackend) AddRoute(_ context.Context, r Route) error {
	row := forwardRow(r)
	code, _, _ := procCreateIpForwardEntry2.Call(uintptr(unsafe.Pointer(&row)))
	if code == errorSuccess || code == errorObjectAlreadyExists {
		return nil
	}
	return winErr("CreateIpForwardEntry2 "+r.String(), code)
}

// DeleteRoute removes one route. An absent route is success.
func (WindowsBackend) DeleteRoute(_ context.Context, r Route) error {
	row := forwardRow(r)
	code, _, _ := procDeleteIpForwardEntry2.Call(uintptr(unsafe.Pointer(&row)))
	if code == errorSuccess || code == errorNotFound {
		return nil
	}
	return winErr("DeleteIpForwardEntry2 "+r.String(), code)
}

// RouteExists reports whether the exact route is present, for probe
// evidence and post-teardown residue checks.
func (WindowsBackend) RouteExists(r Route) (bool, error) {
	row := forwardRow(r)
	code, _, _ := procGetIpForwardEntry2.Call(uintptr(unsafe.Pointer(&row)))
	switch code {
	case errorSuccess:
		return true, nil
	case errorNotFound:
		return false, nil
	default:
		return false, winErr("GetIpForwardEntry2 "+r.String(), code)
	}
}

// InterfaceIndexFromLUID converts a Wintun adapter LUID to the
// interface index routes and DNS settings are keyed by.
func InterfaceIndexFromLUID(luid uint64) (int, error) {
	var index uint32
	code, _, _ := procConvertLuidToIndex.Call(
		uintptr(unsafe.Pointer(&luid)),
		uintptr(unsafe.Pointer(&index)))
	if code != errorSuccess {
		return 0, winErr("ConvertInterfaceLuidToIndex", code)
	}
	return int(index), nil
}

type guid struct {
	Data1 uint32
	Data2 uint16
	Data3 uint16
	Data4 [8]byte
}

// interfaceLUID converts an interface index to the LUID WFP
// FWPM_CONDITION_IP_LOCAL_INTERFACE matches on.
func interfaceLUID(ifIndex int) (uint64, error) {
	var luid uint64
	code, _, _ := procConvertIndexToLuid.Call(
		uintptr(uint32(ifIndex)),
		uintptr(unsafe.Pointer(&luid)))
	if code != errorSuccess {
		return 0, winErr("ConvertInterfaceIndexToLuid", code)
	}
	return luid, nil
}

func interfaceGUID(ifIndex int) (guid, error) {
	luid, err := interfaceLUID(ifIndex)
	if err != nil {
		return guid{}, err
	}
	var g guid
	code, _, _ := procConvertLuidToGuid.Call(
		uintptr(unsafe.Pointer(&luid)),
		uintptr(unsafe.Pointer(&g)))
	if code != errorSuccess {
		return guid{}, winErr("ConvertInterfaceLuidToGuid", code)
	}
	return g, nil
}

// dnsInterfaceSettings mirrors DNS_INTERFACE_SETTINGS (netioapi.h).
type dnsInterfaceSettings struct {
	Version             uint32
	_                   uint32
	Flags               uint64
	Domain              *uint16
	NameServer          *uint16
	SearchList          *uint16
	RegistrationEnabled uint32
	RegisterAdapterName uint32
	EnableLLMNR         uint32
	QueryAdapterName    uint32
	_                   uint32
	ProfileNameServer   *uint16
}

// GetDNS reads the static DNS servers on an interface (empty = DHCP).
func (WindowsBackend) GetDNS(ifIndex int) ([]netip.Addr, error) {
	g, err := interfaceGUID(ifIndex)
	if err != nil {
		return nil, err
	}
	settings := dnsInterfaceSettings{
		Version: dnsInterfaceSettingsVersion1,
		Flags:   dnsSettingNameServer,
	}
	code, _, _ := procGetInterfaceDnsSettings.Call(
		uintptr(unsafe.Pointer(&g)),
		uintptr(unsafe.Pointer(&settings)))
	if code != errorSuccess {
		return nil, winErr("GetInterfaceDnsSettings", code)
	}
	defer procFreeInterfaceDnsSettings.Call(uintptr(unsafe.Pointer(&settings)))
	if settings.NameServer == nil {
		return nil, nil
	}
	return ParseDNSList(syscall.UTF16ToString(utf16Slice(settings.NameServer)))
}

func utf16Slice(p *uint16) []uint16 {
	var out []uint16
	for {
		v := *p
		out = append(out, v)
		if v == 0 {
			return out
		}
		p = (*uint16)(unsafe.Add(unsafe.Pointer(p), 2))
	}
}

// SetDNS sets static servers on the interface (empty restores DHCP
// automatic) and returns the previous servers for exact restore.
//
// apply=true (connect path) fails closed: the TUN adapter may still
// be registering when the transaction runs, and the old behaviour —
// GetInterfaceDnsSettings ERROR_NOT_FOUND silently treated as
// success — left system DNS on the LAN gateway with a healthy-
// looking connection (lucky split test 2026-12-26: auto/global
// resolved via the gateway, answers poisoned). Apply therefore
// retries not-found with a capped budget (100ms x 20) and reads the
// setting back, comparing as a normalized set; any mismatch fails
// the transaction and rolls back rather than leaking silently.
//
// apply=false (revert/recovery) keeps the tolerant semantics: if
// the interface no longer exists its DNS is already gone, so that
// is success with no previous value rather than a stranded journal.
//
// Once the previous servers have been read, they are returned even
// on failure (set error, readback mismatch, ctx cancel): the new
// servers may already be installed, and the transaction's rollback
// must restore the exact original, not fall back to DHCP.
func (b WindowsBackend) SetDNS(ctx context.Context, ifIndex int, servers []netip.Addr, apply bool) ([]netip.Addr, error) {
	const maxAttempts = 20
	var previous []netip.Addr
	attempts := 1
	if apply {
		attempts = maxAttempts
	}
	for attempt := 1; ; attempt++ {
		prev, err := b.GetDNS(ifIndex)
		if err == nil {
			previous = prev
			break
		}
		var errno syscall.Errno
		notFound := errors.As(err, &errno) && uintptr(errno) == errorNotFound
		if notFound && !apply {
			return nil, nil
		}
		if !notFound || attempt >= attempts {
			if apply {
				b.logf("nettx dns apply if=%d failed after %d attempt(s): %v", ifIndex, attempt, err)
			}
			return nil, err
		}
		select {
		case <-ctx.Done():
			return nil, ctx.Err()
		case <-time.After(100 * time.Millisecond):
		}
	}
	// From here on previous is known: every failure returns it, so
	// rollback restores the exact original servers even when the set
	// landed but verification failed.
	g, err := interfaceGUID(ifIndex)
	if err != nil {
		return previous, err
	}
	nameServer, err := syscall.UTF16PtrFromString(FormatDNSList(servers))
	if err != nil {
		return previous, err
	}
	settings := dnsInterfaceSettings{
		Version:    dnsInterfaceSettingsVersion1,
		Flags:      dnsSettingNameServer,
		NameServer: nameServer,
	}
	code, _, _ := procSetInterfaceDnsSettings.Call(
		uintptr(unsafe.Pointer(&g)),
		uintptr(unsafe.Pointer(&settings)))
	if code != errorSuccess {
		return previous, winErr("SetInterfaceDnsSettings", code)
	}
	if apply {
		// Read back and verify: a set that did not stick (group
		// policy, third-party DNS tools, adapter churn) must fail
		// the connect loudly, not leak quietly.
		var got []netip.Addr
		for attempt := 1; ; attempt++ {
			got, err = b.GetDNS(ifIndex)
			if err == nil && DNSSetsEqual(got, servers) {
				break
			}
			if attempt >= maxAttempts {
				b.logf("nettx dns apply if=%d readback mismatch want=%v got=%v err=%v",
					ifIndex, servers, got, err)
				return previous, fmt.Errorf(
					"nettx: DNS readback on interface %d = %v, want %v (err=%v)",
					ifIndex, got, servers, err)
			}
			select {
			case <-ctx.Done():
				return previous, ctx.Err()
			case <-time.After(100 * time.Millisecond):
			}
		}
		b.logf("nettx dns apply if=%d servers=%v readback ok", ifIndex, servers)
	}
	return previous, nil
}
