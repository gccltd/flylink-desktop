//go:build windows

package wintun

import (
	"context"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"sync"
	"syscall"
	"time"
	"unsafe"

	"golang.org/x/sys/windows"

	"flylink/windows-helper/internal/engine"
	"flylink/windows-helper/internal/nettx"
)

// Adapter is one Wintun adapter + session. All DLL entry points are
// resolved from the explicitly configured wintun.dll path (never a
// PATH search). The driver (wintun.sys) is installed by wintun.dll on
// first use; provisioning/signing of the DLL is a release-gate item.
type Adapter struct {
	dll     *syscall.DLL
	handle  uintptr
	session uintptr
	readEvt uintptr
	name    string
	luid    uint64
	ifIndex int
	closed  sync.Once
}

const (
	sessionCapacity     = 0x400000 // 4 MiB ring, power of two in [128KiB, 64MiB]
	errorNoMoreItems    = 259
	waitObject0         = 0
	waitTimeout         = 0x102
	afInet              = 2
	afInet6             = 23
	ipDadStatePreferred = 4
)

var (
	iphlpapi = syscall.NewLazyDLL("iphlpapi.dll")
	kernel32 = syscall.NewLazyDLL("kernel32.dll")

	procWaitForSingleObject      = kernel32.NewProc("WaitForSingleObject")
	procInitializeUnicastAddress = iphlpapi.NewProc("InitializeUnicastIpAddressEntry")
	procCreateUnicastAddress     = iphlpapi.NewProc("CreateUnicastIpAddressEntry")
	procDeleteUnicastAddress     = iphlpapi.NewProc("DeleteUnicastIpAddressEntry")
	procInitializeIpInterface    = iphlpapi.NewProc("InitializeIpInterfaceEntry")
	procGetIpInterface           = iphlpapi.NewProc("GetIpInterfaceEntry")
	procSetIpInterface           = iphlpapi.NewProc("SetIpInterfaceEntry")
)

func loadDLL(path string) (*syscall.DLL, error) {
	if path == "" {
		return nil, &engine.Error{Category: engine.CatTunFailed,
			Detail: "wintun.dll controlled path not resolved"}
	}
	dll, err := syscall.LoadDLL(path)
	if err != nil {
		return nil, &engine.Error{Category: engine.CatTunFailed,
			Detail: fmt.Sprintf("load %s: %v", path, err)}
	}
	return dll, nil
}

// CreateAdapter creates (or opens the existing) named adapter and
// starts a session. Requires administrator/SYSTEM.
func CreateAdapter(dllPath, name string) (*Adapter, error) {
	dll, err := loadDLL(dllPath)
	if err != nil {
		return nil, err
	}
	create, err := dll.FindProc("WintunCreateAdapter")
	if err != nil {
		return nil, err
	}
	namePtr, _ := syscall.UTF16PtrFromString(name)
	typePtr, _ := syscall.UTF16PtrFromString("FlyLink")
	handle, _, callErr := create.Call(
		uintptr(unsafe.Pointer(namePtr)),
		uintptr(unsafe.Pointer(typePtr)),
		0, // no requested GUID; name is the identity
	)
	if handle == 0 {
		return nil, &engine.Error{Category: engine.CatTunFailed,
			Detail: fmt.Sprintf("WintunCreateAdapter(%s): %v", name, callErr)}
	}
	a := &Adapter{dll: dll, handle: handle, name: name}
	getLUID, err := dll.FindProc("WintunGetAdapterLUID")
	if err == nil {
		getLUID.Call(handle, uintptr(unsafe.Pointer(&a.luid)))
	}
	if a.luid != 0 {
		if idx, err := nettx.InterfaceIndexFromLUID(a.luid); err == nil {
			a.ifIndex = idx
		}
	}
	start, err := dll.FindProc("WintunStartSession")
	if err != nil {
		a.closeAdapter()
		return nil, err
	}
	session, _, callErr := start.Call(handle, sessionCapacity)
	if session == 0 {
		a.closeAdapter()
		return nil, &engine.Error{Category: engine.CatTunFailed,
			Detail: fmt.Sprintf("WintunStartSession: %v", callErr)}
	}
	a.session = session
	getEvt, err := dll.FindProc("WintunGetReadWaitEvent")
	if err != nil {
		a.Close()
		return nil, err
	}
	evt, _, _ := getEvt.Call(session)
	a.readEvt = evt
	return a, nil
}

func (a *Adapter) closeAdapter() {
	if a.handle == 0 {
		return
	}
	if proc, err := a.dll.FindProc("WintunCloseAdapter"); err == nil {
		proc.Call(a.handle)
	}
	a.handle = 0
}

// Close ends the session and closes the adapter; Windows removes the
// adapter once the last handle closes. Idempotent.
func (a *Adapter) Close() error {
	var err error
	a.closed.Do(func() {
		if a.session != 0 {
			if proc, ferr := a.dll.FindProc("WintunEndSession"); ferr == nil {
				proc.Call(a.session)
			}
			a.session = 0
		}
		a.closeAdapter()
		// Verify residue zero: the interface must disappear.
		if a.name != "" {
			for i := 0; i < 50; i++ {
				if _, ferr := net.InterfaceByName(a.name); ferr != nil {
					return
				}
				time.Sleep(100 * time.Millisecond)
			}
			err = &engine.Error{Category: engine.CatTunFailed,
				Detail: fmt.Sprintf("adapter %s still present after close (residue)", a.name)}
		}
	})
	return err
}

func (a *Adapter) IfIndex() int { return a.ifIndex }
func (a *Adapter) LUID() uint64 { return a.luid }

// Receive waits for and returns one packet from the session ring.
func (a *Adapter) Receive() ([]byte, func(), error) {
	recv, err := a.dll.FindProc("WintunReceivePacket")
	if err != nil {
		return nil, nil, err
	}
	releaseProc, err := a.dll.FindProc("WintunReleaseReceivePacket")
	if err != nil {
		return nil, nil, err
	}
	for {
		if a.session == 0 {
			return nil, nil, context.Canceled
		}
		var size uint32
		pkt, _, callErr := recv.Call(a.session, uintptr(unsafe.Pointer(&size)))
		if pkt != 0 {
			data := unsafe.Slice((*byte)(*(*unsafe.Pointer)(unsafe.Pointer(&pkt))), size) // DLL ring pointer
			release := func() { releaseProc.Call(a.session, pkt) }
			return data, release, nil
		}
		if errno, ok := callErr.(syscall.Errno); ok && uintptr(errno) == errorNoMoreItems {
			if a.readEvt != 0 {
				r, _, _ := procWaitForSingleObject.Call(a.readEvt, 200)
				if r == waitTimeout {
					continue
				}
				if r != waitObject0 {
					return nil, nil, fmt.Errorf("WaitForSingleObject: %d", r)
				}
			} else {
				time.Sleep(5 * time.Millisecond)
			}
			continue
		}
		return nil, nil, fmt.Errorf("WintunReceivePacket: %v", callErr)
	}
}

// Send injects one packet into the adapter.
func (a *Adapter) Send(packet []byte) error {
	alloc, err := a.dll.FindProc("WintunAllocateSendPacket")
	if err != nil {
		return err
	}
	send, err := a.dll.FindProc("WintunSendPacket")
	if err != nil {
		return err
	}
	ptr, _, callErr := alloc.Call(a.session, uintptr(len(packet)))
	if ptr == 0 {
		return fmt.Errorf("WintunAllocateSendPacket(%d): %v", len(packet), callErr)
	}
	dst := unsafe.Slice((*byte)(*(*unsafe.Pointer)(unsafe.Pointer(&ptr))), len(packet)) // DLL ring pointer
	copy(dst, packet)
	send.Call(a.session, ptr)
	return nil
}

// SetMTU sets the interface MTU for one family via IP Helper.
func SetMTU(ifIndex int, ipv6 bool, mtu int) error {
	if err := ValidateMTU(mtu); err != nil {
		return err
	}
	var row windows.MibIpInterfaceRow
	procInitializeIpInterface.Call(uintptr(unsafe.Pointer(&row)))
	row.Family = afInet
	if ipv6 {
		row.Family = afInet6
	}
	row.InterfaceIndex = uint32(ifIndex)
	if r, _, _ := procGetIpInterface.Call(uintptr(unsafe.Pointer(&row))); r != 0 {
		return fmt.Errorf("GetIpInterfaceEntry(if=%d v6=%v): error %d", ifIndex, ipv6, r)
	}
	row.NlMtu = uint32(mtu)
	// SitePrefixLength must be zeroed for SetIpInterfaceEntry on
	// current Windows builds (it is output-only in practice).
	row.SitePrefixLength = 0
	if r, _, _ := procSetIpInterface.Call(uintptr(unsafe.Pointer(&row))); r != 0 {
		return fmt.Errorf("SetIpInterfaceEntry(if=%d v6=%v mtu=%d): error %d", ifIndex, ipv6, mtu, r)
	}
	return nil
}

// AssignAddress adds a unicast address (CIDR) to the interface.
func AssignAddress(luid uint64, ifIndex int, cidr string) error {
	prefix, err := netip.ParsePrefix(cidr)
	if err != nil {
		return err
	}
	var row windows.MibUnicastIpAddressRow
	procInitializeUnicastAddress.Call(uintptr(unsafe.Pointer(&row)))
	addr := prefix.Addr()
	if addr.Is4() {
		raw := (*windows.RawSockaddrInet4)(unsafe.Pointer(&row.Address))
		raw.Family = afInet
		raw.Addr = addr.As4()
	} else {
		raw := (*windows.RawSockaddrInet6)(unsafe.Pointer(&row.Address))
		raw.Family = afInet6
		raw.Addr = addr.As16()
	}
	row.InterfaceLuid = luid
	row.InterfaceIndex = uint32(ifIndex)
	row.OnLinkPrefixLength = uint8(prefix.Bits())
	row.DadState = ipDadStatePreferred
	if r, _, _ := procCreateUnicastAddress.Call(uintptr(unsafe.Pointer(&row))); r != 0 {
		// 5010 = ERROR_OBJECT_ALREADY_EXISTS: retry-safe.
		if r == 5010 {
			return nil
		}
		return fmt.Errorf("CreateUnicastIpAddressEntry(%s): error %d", cidr, r)
	}
	return nil
}

// CleanupStaleAdapter removes a leftover adapter from a crashed helper
// run: open by name and close it, then verify the interface is gone.
// A nonexistent adapter is success (residue already zero).
func CleanupStaleAdapter(dllPath, name string) error {
	if _, err := net.InterfaceByName(name); err != nil {
		return nil
	}
	dll, err := loadDLL(dllPath)
	if err != nil {
		return err
	}
	open, err := dll.FindProc("WintunOpenAdapter")
	if err != nil {
		return err
	}
	namePtr, _ := syscall.UTF16PtrFromString(name)
	handle, _, callErr := open.Call(uintptr(unsafe.Pointer(namePtr)))
	if handle == 0 {
		return &engine.Error{Category: engine.CatTunFailed,
			Detail: fmt.Sprintf("WintunOpenAdapter(%s) stale cleanup: %v", name, callErr)}
	}
	if proc, ferr := dll.FindProc("WintunCloseAdapter"); ferr == nil {
		proc.Call(handle)
	}
	for i := 0; i < 50; i++ {
		if _, ferr := net.InterfaceByName(name); ferr != nil {
			return nil
		}
		time.Sleep(100 * time.Millisecond)
	}
	return &engine.Error{Category: engine.CatTunFailed,
		Detail: fmt.Sprintf("stale adapter %s still present after cleanup", name)}
}

// Device adapts Adapter to engine.TunDevice for helper mode.
type Device struct {
	DLLPath string
	// PinnedSHA256, when set, is verified before the DLL is loaded.
	PinnedSHA256 string
	// Sink/Source wire the packet pump to an engine that consumes raw
	// packets. Both nil (stock Mihomo) refuses Open honestly.
	Sink   func([]byte) error
	Source <-chan []byte
	Log    func(string)

	adapter *Adapter
	cancel  context.CancelFunc
	stats   Stats
}

func (d *Device) Open(ctx context.Context, cfg engine.TunConfig) (int, error) {
	if d.Sink == nil && d.Source == nil {
		return 0, &engine.Error{Category: engine.CatTunMode,
			Detail: "helper-owned Wintun session has no packet sink wired (stock Mihomo TUN inbound owns the adapter; use tun.mode=engine)"}
	}
	if err := VerifyDLL(d.DLLPath, d.PinnedSHA256); err != nil {
		return 0, err
	}
	adapter, err := CreateAdapter(d.DLLPath, cfg.Name)
	if err != nil {
		return 0, err
	}
	d.adapter = adapter
	if cfg.Address4 != "" {
		if err := AssignAddress(adapter.LUID(), adapter.IfIndex(), cfg.Address4); err != nil {
			adapter.Close()
			return 0, &engine.Error{Category: engine.CatTunFailed, Detail: err.Error()}
		}
	}
	if cfg.Address6 != "" {
		if err := AssignAddress(adapter.LUID(), adapter.IfIndex(), cfg.Address6); err != nil {
			adapter.Close()
			return 0, &engine.Error{Category: engine.CatTunFailed, Detail: err.Error()}
		}
	}
	if err := SetMTU(adapter.IfIndex(), false, cfg.MTU); err != nil {
		adapter.Close()
		return 0, &engine.Error{Category: engine.CatTunFailed, Detail: err.Error()}
	}
	if cfg.Address6 != "" {
		if err := SetMTU(adapter.IfIndex(), true, cfg.MTU); err != nil {
			adapter.Close()
			return 0, &engine.Error{Category: engine.CatTunFailed, Detail: err.Error()}
		}
	}
	pumpCtx, cancel := context.WithCancel(context.Background())
	d.cancel = cancel
	go func() {
		if err := Pump(pumpCtx, adapter, cfg.MTU, d.Sink, d.Source, &d.stats); err != nil &&
			!errors.Is(err, context.Canceled) && d.Log != nil {
			d.Log(engine.Redact(fmt.Sprintf("wintun pump ended: %v", err)))
		}
	}()
	return adapter.IfIndex(), nil
}

func (d *Device) Close() error {
	if d.cancel != nil {
		d.cancel()
	}
	if d.adapter != nil {
		err := d.adapter.Close()
		d.adapter = nil
		return err
	}
	return nil
}

func (d *Device) IfIndex() int {
	if d.adapter == nil {
		return 0
	}
	return d.adapter.IfIndex()
}
