//go:build windows && amd64

package nettx

import (
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"sync"
	"syscall"
	"unsafe"
)

// WFP kill switch backend (fwpuclnt.dll).
//
// Why WFP and not Windows Firewall rules: firewall block rules win
// over allow rules, so "block everything except the endpoint" cannot
// be expressed there. In WFP, filters in one sublayer arbitrate by
// weight, so a high-weight permit genuinely beats the low-weight
// block-all (see killswitch.go for the rule plan and weights).
//
// Lifetime: the engine session is opened with
// FWPM_SESSION_FLAG_DYNAMIC and the provider, sublayer and filters
// are added inside one WFP transaction. Dynamic objects are deleted
// by BFE when the session closes or the owning process exits, so a
// crashed/killed helper cannot strand a block-all on the machine;
// DisableKillSwitch additionally deletes every object explicitly
// before closing the session. Crash recovery (Recover) in a fresh
// process therefore finds nothing to disable and succeeds, while the
// journal still drives route/DNS teardown. Nothing is persistent:
// no object survives a reboot either.
//
// The struct layouts below mirror fwpmtypes.h on 64-bit Windows and
// are pinned by size tests; other architectures fail closed in
// wfp_windows_other.go until their layouts are verified.
var (
	fwpuclnt = syscall.NewLazyDLL("fwpuclnt.dll")

	procFwpmEngineOpen        = fwpuclnt.NewProc("FwpmEngineOpen0")
	procFwpmEngineClose       = fwpuclnt.NewProc("FwpmEngineClose0")
	procFwpmTransactionBegin  = fwpuclnt.NewProc("FwpmTransactionBegin0")
	procFwpmTransactionCommit = fwpuclnt.NewProc("FwpmTransactionCommit0")
	procFwpmTransactionAbort  = fwpuclnt.NewProc("FwpmTransactionAbort0")
	procFwpmProviderAdd       = fwpuclnt.NewProc("FwpmProviderAdd0")
	procFwpmProviderDelete    = fwpuclnt.NewProc("FwpmProviderDeleteByKey0")
	procFwpmProviderGet       = fwpuclnt.NewProc("FwpmProviderGetByKey0")
	procFwpmSubLayerAdd       = fwpuclnt.NewProc("FwpmSubLayerAdd0")
	procFwpmSubLayerDelete    = fwpuclnt.NewProc("FwpmSubLayerDeleteByKey0")
	procFwpmSubLayerGet       = fwpuclnt.NewProc("FwpmSubLayerGetByKey0")
	procFwpmFilterAdd         = fwpuclnt.NewProc("FwpmFilterAdd0")
	procFwpmFilterDeleteByID  = fwpuclnt.NewProc("FwpmFilterDeleteById0")
	procFwpmFreeMemory        = fwpuclnt.NewProc("FwpmFreeMemory0")
)

const (
	rpcCAuthnWinNT         = 10
	fwpmSessionFlagDynamic = 0x00000001

	// FWP_DATA_TYPE values used here.
	fwpUint8        = 1
	fwpUint16       = 2
	fwpUint64       = 4
	fwpV4AddrMask   = 0x100
	fwpV6AddrMask   = 0x101
	fwpMatchEqual   = 0
	fwpActionBlock  = 0x00001001
	fwpActionPermit = 0x00001002

	// FWPM_FILTER_FLAG_CLEAR_ACTION_RIGHT: our decision in this
	// maximum-weight sublayer is final for ALE connect authorisation
	// and cannot be vetoed by lower sublayers (e.g. firewall rules).
	// Other layers (inbound accept, transport) are unaffected.
	fwpmFilterFlagClearActionRight = 0x00000008

	// FWP_E_* codes treated as "already gone" during teardown.
	fwpErrFilterNotFound   = 0x80320003
	fwpErrProviderNotFound = 0x80320005
	fwpErrSubLayerNotFound = 0x80320007
	fwpErrNotFound         = 0x80320008
)

// Fixed provider/sublayer identity so residue can be looked up by key
// after teardown (KillSwitchResidue) and in netsh wfp show state.
var (
	killSwitchProviderGUID = guid{0xa4a36b03, 0xbf42, 0x4176,
		[8]byte{0xb0, 0xb4, 0x12, 0x21, 0x74, 0x02, 0x48, 0x28}}
	killSwitchSubLayerGUID = guid{0x73582bab, 0x4bbc, 0x47b8,
		[8]byte{0xac, 0x0d, 0xbf, 0x59, 0x74, 0x00, 0x8a, 0x82}}

	// fwpmu.h layer and condition identifiers.
	layerALEAuthConnectV4 = guid{0xc38d57d1, 0x05a7, 0x4c33,
		[8]byte{0x90, 0x4f, 0x7f, 0xbc, 0xee, 0xe6, 0x0e, 0x82}}
	layerALEAuthConnectV6 = guid{0x4a72393b, 0x319f, 0x44bc,
		[8]byte{0x84, 0xc3, 0xba, 0x54, 0xdc, 0xb3, 0xb6, 0xb4}}
	condIPRemoteAddress = guid{0xb235ae9a, 0x1d64, 0x49b8,
		[8]byte{0xa4, 0x4c, 0x5f, 0xf3, 0xd9, 0x09, 0x50, 0x45}}
	condIPLocalInterface = guid{0x4cd62a49, 0x59c3, 0x4969,
		[8]byte{0xb7, 0xf3, 0xbd, 0xa5, 0xd3, 0x28, 0x90, 0xa4}}
	condIPProtocol = guid{0x3971ef2b, 0x623e, 0x4f9a,
		[8]byte{0x8c, 0xb1, 0x6e, 0x79, 0xb8, 0x06, 0xb9, 0xa7}}
	condIPLocalPort = guid{0x0c1ba1af, 0x5765, 0x453f,
		[8]byte{0xaf, 0x22, 0xa8, 0xf7, 0x91, 0xac, 0x77, 0x5b}}
	condIPRemotePort = guid{0xc35a604d, 0xd22b, 0x4e1a,
		[8]byte{0x91, 0xb4, 0x68, 0xf6, 0x74, 0xee, 0x67, 0x4b}}
)

// fwpmtypes.h layouts (64-bit). The blank fields are the C padding.
type fwpmDisplayData struct {
	Name        *uint16
	Description *uint16
}

type fwpByteBlob struct {
	Size uint32
	_    uint32
	Data *byte
}

// fwpValue mirrors FWP_VALUE0 / FWP_CONDITION_VALUE0: a type tag and
// an 8-byte union holding either an integer or a pointer (as uintptr).
type fwpValue struct {
	Type  uint32
	_     uint32
	Value uint64
}

type fwpmSession struct {
	SessionKey         guid
	DisplayData        fwpmDisplayData
	Flags              uint32
	TxnWaitTimeoutInMS uint32
	ProcessID          uint32
	_                  uint32
	SID                uintptr
	Username           *uint16
	KernelMode         int32
	_                  int32
}

type fwpmProvider struct {
	ProviderKey  guid
	DisplayData  fwpmDisplayData
	Flags        uint32
	_            uint32
	ProviderData fwpByteBlob
	ServiceName  *uint16
}

type fwpmSubLayer struct {
	SubLayerKey  guid
	DisplayData  fwpmDisplayData
	Flags        uint32
	_            uint32
	ProviderKey  *guid
	ProviderData fwpByteBlob
	Weight       uint16
	_            [6]byte
}

type fwpmAction struct {
	Type       uint32
	_          uint32
	FilterType guid
}

type fwpmFilterCondition struct {
	FieldKey  guid
	MatchType uint32
	_         uint32
	Value     fwpValue
}

type fwpmFilter struct {
	FilterKey           guid
	DisplayData         fwpmDisplayData
	Flags               uint32
	_                   uint32
	ProviderKey         *guid
	ProviderData        fwpByteBlob
	LayerKey            guid
	SubLayerKey         guid
	Weight              fwpValue
	NumFilterConditions uint32
	_                   uint32
	FilterCondition     *fwpmFilterCondition
	Action              fwpmAction
	RawContext          [16]byte // union { UINT64; GUID }
	Reserved            *guid
	FilterID            uint64
	EffectiveWeight     fwpValue
}

// fwpV4AddrAndMask: address and mask as host-order uint32 values
// (127.0.0.0/8 is addr 0x7f000000, mask 0xff000000).
type fwpV4AddrAndMask struct {
	Addr uint32
	Mask uint32
}

type fwpV6AddrAndMask struct {
	Addr         [16]byte
	PrefixLength uint8
}

func wfpErr(op string, code uintptr) error {
	return fmt.Errorf("nettx: %s failed: FWP error 0x%08x", op, uint32(code))
}

func wfpCall(op string, proc *syscall.LazyProc, args ...uintptr) error {
	code, _, _ := proc.Call(args...)
	if code != 0 {
		return wfpErr(op, code)
	}
	return nil
}

// One kill switch per process: the dynamic session is process-owned,
// so the state is package-level rather than per-backend-instance.
// That also makes DisableKillSwitch work from a fresh WindowsBackend
// value in the same process (Recover after a failed Apply).
type wfpKillSwitchState struct {
	engine    uintptr
	ks        KillSwitch
	filterIDs []uint64
}

var (
	wfpMu     sync.Mutex
	wfpActive *wfpKillSwitchState
)

// KillSwitchActive reports whether this process currently holds the
// dynamic WFP session.
func KillSwitchActive() bool {
	wfpMu.Lock()
	defer wfpMu.Unlock()
	return wfpActive != nil
}

func openWFPEngine(dynamic bool) (uintptr, error) {
	name, err := syscall.UTF16PtrFromString("FlyLink kill switch")
	if err != nil {
		return 0, err
	}
	session := fwpmSession{
		DisplayData:        fwpmDisplayData{Name: name},
		TxnWaitTimeoutInMS: 5000,
	}
	if dynamic {
		session.Flags = fwpmSessionFlagDynamic
	}
	var engine uintptr
	code, _, _ := procFwpmEngineOpen.Call(
		0, rpcCAuthnWinNT, 0,
		uintptr(unsafe.Pointer(&session)),
		uintptr(unsafe.Pointer(&engine)))
	if code != 0 {
		return 0, wfpErr("FwpmEngineOpen0", code)
	}
	return engine, nil
}

// EnableKillSwitch installs the rule plan in a dynamic WFP session,
// atomically: provider, sublayer and every filter are added inside
// one transaction, so a failure leaves no partial switch behind and
// Apply's rollback only has routes/DNS to revert. Re-enabling with
// the identical configuration is a success (retry-safety); enabling
// a different configuration while one is active is an error and the
// existing protection stays up.
func (WindowsBackend) EnableKillSwitch(_ context.Context, ks KillSwitch) error {
	// Full kill switch when Enabled; otherwise the always-on DNS
	// guard sub-plan (no block-all). Both share the fixed-resolver
	// permits so Mihomo's direct-nameserver egress survives.
	build := BuildDNSGuardRules
	if ks.Enabled {
		build = BuildKillSwitchRules
	}
	rules, err := build(ks)
	if err != nil {
		return err
	}
	tunLUID, err := interfaceLUID(ks.TunIfIndex)
	if err != nil {
		return fmt.Errorf("nettx: kill switch TUN interface %d: %w", ks.TunIfIndex, err)
	}

	wfpMu.Lock()
	defer wfpMu.Unlock()
	if wfpActive != nil {
		if wfpActive.ks == ks {
			return nil
		}
		return errors.New("nettx: kill switch already enabled with a different configuration; disable it first")
	}

	engine, err := openWFPEngine(true)
	if err != nil {
		return err
	}
	// fail tears the half-built switch down: aborting the transaction
	// and closing the dynamic session removes anything already added.
	fail := func(cause error) error {
		procFwpmTransactionAbort.Call(engine)
		procFwpmEngineClose.Call(engine)
		return cause
	}
	if err := wfpCall("FwpmTransactionBegin0", procFwpmTransactionBegin, engine, 0); err != nil {
		procFwpmEngineClose.Call(engine)
		return err
	}

	providerName, _ := syscall.UTF16PtrFromString("FlyLink Desktop")
	provider := fwpmProvider{
		ProviderKey: killSwitchProviderGUID,
		DisplayData: fwpmDisplayData{Name: providerName},
		// Flags 0: not persistent; the dynamic session owns it.
	}
	if err := wfpCall("FwpmProviderAdd0", procFwpmProviderAdd,
		engine, uintptr(unsafe.Pointer(&provider)), 0); err != nil {
		return fail(err)
	}
	subLayerName, _ := syscall.UTF16PtrFromString("FlyLink kill switch")
	subLayer := fwpmSubLayer{
		SubLayerKey: killSwitchSubLayerGUID,
		DisplayData: fwpmDisplayData{Name: subLayerName},
		ProviderKey: &killSwitchProviderGUID,
		Weight:      0xFFFF, // highest sublayer weight
	}
	if err := wfpCall("FwpmSubLayerAdd0", procFwpmSubLayerAdd,
		engine, uintptr(unsafe.Pointer(&subLayer)), 0); err != nil {
		return fail(err)
	}

	filterIDs := make([]uint64, 0, len(rules))
	for _, rule := range rules {
		build, err := buildWFPFilter(rule, tunLUID)
		if err != nil {
			return fail(err)
		}
		var filterID uint64
		code, _, _ := procFwpmFilterAdd.Call(
			engine,
			uintptr(unsafe.Pointer(&build.filter)),
			0,
			uintptr(unsafe.Pointer(&filterID)))
		if code != 0 {
			return fail(wfpErr("FwpmFilterAdd0 "+rule.String(), code))
		}
		filterIDs = append(filterIDs, filterID)
	}
	if err := wfpCall("FwpmTransactionCommit0", procFwpmTransactionCommit, engine); err != nil {
		return fail(err)
	}
	wfpActive = &wfpKillSwitchState{engine: engine, ks: ks, filterIDs: filterIDs}
	return nil
}

// DisableKillSwitch removes every filter, the sublayer and the
// provider, then closes the dynamic session (which by itself would
// delete all of them). It is a no-op success when this process holds
// no session — including Recover in a fresh process after a crash,
// where BFE already deleted the dynamic objects with the old process.
func (WindowsBackend) DisableKillSwitch(_ context.Context) error {
	wfpMu.Lock()
	defer wfpMu.Unlock()
	if wfpActive == nil {
		return nil
	}
	state := wfpActive
	var errs []error
	for _, id := range state.filterIDs {
		code, _, _ := procFwpmFilterDeleteByID.Call(state.engine, uintptr(id))
		if code != 0 && code != fwpErrFilterNotFound && code != fwpErrNotFound {
			errs = append(errs, wfpErr(fmt.Sprintf("FwpmFilterDeleteById0 %d", id), code))
		}
	}
	code, _, _ := procFwpmSubLayerDelete.Call(
		state.engine, uintptr(unsafe.Pointer(&killSwitchSubLayerGUID)))
	if code != 0 && code != fwpErrSubLayerNotFound && code != fwpErrNotFound {
		errs = append(errs, wfpErr("FwpmSubLayerDeleteByKey0", code))
	}
	code, _, _ = procFwpmProviderDelete.Call(
		state.engine, uintptr(unsafe.Pointer(&killSwitchProviderGUID)))
	if code != 0 && code != fwpErrProviderNotFound && code != fwpErrNotFound {
		errs = append(errs, wfpErr("FwpmProviderDeleteByKey0", code))
	}
	// Closing the dynamic session is the authoritative teardown: if
	// it succeeds the objects are gone even if an explicit delete
	// above raced BFE, so only a close failure keeps the state (and
	// the journal, via the returned error) for a later retry.
	if err := wfpCall("FwpmEngineClose0", procFwpmEngineClose, state.engine); err != nil {
		return errors.Join(append(errs, err)...)
	}
	wfpActive = nil
	return nil
}

// KillSwitchResidue reports whether the kill switch provider or
// sublayer still exists in BFE, looked up by their fixed GUIDs from
// a separate non-dynamic session. Probe/recovery evidence: after
// DisableKillSwitch (or after the owning process died) this must be
// false. An error means residue could not be determined and must not
// be reported as clean.
func KillSwitchResidue() (bool, error) {
	if KillSwitchActive() {
		return true, nil
	}
	engine, err := openWFPEngine(false)
	if err != nil {
		return false, err
	}
	defer procFwpmEngineClose.Call(engine)
	for _, probe := range []struct {
		op   string
		proc *syscall.LazyProc
		key  *guid
	}{
		{"FwpmProviderGetByKey0", procFwpmProviderGet, &killSwitchProviderGUID},
		{"FwpmSubLayerGetByKey0", procFwpmSubLayerGet, &killSwitchSubLayerGUID},
	} {
		var object uintptr
		code, _, _ := probe.proc.Call(
			engine,
			uintptr(unsafe.Pointer(probe.key)),
			uintptr(unsafe.Pointer(&object)))
		switch code {
		case 0:
			procFwpmFreeMemory.Call(uintptr(unsafe.Pointer(&object)))
			return true, nil
		case fwpErrProviderNotFound, fwpErrSubLayerNotFound, fwpErrNotFound:
			continue
		default:
			return false, wfpErr(probe.op, code)
		}
	}
	return false, nil
}

// wfpFilterBuild keeps every allocation the filter points at alive
// until FwpmFilterAdd0 returns.
type wfpFilterBuild struct {
	filter fwpmFilter
	conds  []fwpmFilterCondition
	v4     []*fwpV4AddrAndMask
	v6     []*fwpV6AddrAndMask
	name   *uint16
	// tunLUID backs the FWP_UINT64 condition value: the union holds
	// a *pointer* to the LUID, not the LUID itself (fwpmtypes.h
	// FWP_CONDITION_VALUE0.uint64 is UINT64*). Storing the value
	// made BFE dereference the LUID as an address and crash the
	// engine process (0xc0000005 in FwpmFilterAdd0).
	tunLUID uint64
}

func buildWFPFilter(rule KillSwitchRule, tunLUID uint64) (*wfpFilterBuild, error) {
	name, err := syscall.UTF16PtrFromString("FlyLink kill switch: " + rule.Name)
	if err != nil {
		return nil, err
	}
	b := &wfpFilterBuild{name: name, tunLUID: tunLUID}
	layer := layerALEAuthConnectV4
	if rule.IPv6 {
		layer = layerALEAuthConnectV6
	}
	action := uint32(fwpActionBlock)
	if rule.Permit {
		action = fwpActionPermit
	}
	b.filter = fwpmFilter{
		DisplayData: fwpmDisplayData{Name: name},
		Flags:       fwpmFilterFlagClearActionRight,
		ProviderKey: &killSwitchProviderGUID,
		LayerKey:    layer,
		SubLayerKey: killSwitchSubLayerGUID,
		Weight:      fwpValue{Type: fwpUint8, Value: uint64(rule.Weight)},
		Action:      fwpmAction{Type: action},
	}
	for _, c := range rule.Conditions {
		cond := fwpmFilterCondition{MatchType: fwpMatchEqual}
		switch c.Kind {
		case CondRemotePrefix:
			cond.FieldKey = condIPRemoteAddress
			if c.Prefix.Addr().Is4() {
				b4 := c.Prefix.Addr().As4()
				mask := uint32(0)
				if bits := c.Prefix.Bits(); bits > 0 {
					mask = ^uint32(0) << (32 - bits)
				}
				am := &fwpV4AddrAndMask{
					Addr: binary.BigEndian.Uint32(b4[:]),
					Mask: mask,
				}
				b.v4 = append(b.v4, am)
				cond.Value = fwpValue{Type: fwpV4AddrMask,
					Value: uint64(uintptr(unsafe.Pointer(am)))}
			} else {
				am := &fwpV6AddrAndMask{
					Addr:         c.Prefix.Addr().As16(),
					PrefixLength: uint8(c.Prefix.Bits()),
				}
				b.v6 = append(b.v6, am)
				cond.Value = fwpValue{Type: fwpV6AddrMask,
					Value: uint64(uintptr(unsafe.Pointer(am)))}
			}
		case CondTunInterface:
			cond.FieldKey = condIPLocalInterface
			cond.Value = fwpValue{Type: fwpUint64,
				Value: uint64(uintptr(unsafe.Pointer(&b.tunLUID)))}
		case CondProtocol:
			cond.FieldKey = condIPProtocol
			cond.Value = fwpValue{Type: fwpUint8, Value: uint64(c.Protocol)}
		case CondLocalPort:
			cond.FieldKey = condIPLocalPort
			cond.Value = fwpValue{Type: fwpUint16, Value: uint64(c.Port)}
		case CondRemotePort:
			cond.FieldKey = condIPRemotePort
			cond.Value = fwpValue{Type: fwpUint16, Value: uint64(c.Port)}
		default:
			return nil, fmt.Errorf("nettx: kill switch rule %s has unknown condition kind %d",
				rule.Name, c.Kind)
		}
		b.conds = append(b.conds, cond)
	}
	b.filter.NumFilterConditions = uint32(len(b.conds))
	if len(b.conds) > 0 {
		b.filter.FilterCondition = &b.conds[0]
	}
	return b, nil
}
