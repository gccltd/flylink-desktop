//go:build windows

package main

import (
	"bufio"
	"encoding/json"
	"fmt"
	"os"
	"sync"
	"sync/atomic"
	"syscall"
	"time"
	"unsafe"

	"flylink/windows-helper/internal/ipc"
)

// Real Named Pipe transport (nine-item #1/#2/#3 transport half):
//   - pipe created with an explicit DACL (SYSTEM + target user SID only,
//     NETWORK/ANONYMOUS denied), PIPE_REJECT_REMOTE_CLIENTS;
//   - client PID via GetNamedPipeClientProcessId, SID/integrity via the
//     process token, session via ProcessIdToSessionId, image path and
//     creation time collected for the Authorize() matrix;
//   - SID binding (client SID == DACL user SID) always enforced; the
//     full image/signer matrix is enforced when
//     FLYLINK_REQUIRE_CLIENT_IDENTITY=1 (service posture, needs signed
//     builds). Dev-mode allowance is logged on every connection.
//
// Signer/hash collection (Authenticode) is not implemented yet: signing
// is a release gate, and Authorize() fails closed without it.

var (
	kernel32 = syscall.NewLazyDLL("kernel32.dll")
	advapi32 = syscall.NewLazyDLL("advapi32.dll")

	procCreateNamedPipeW    = kernel32.NewProc("CreateNamedPipeW")
	procConnectNamedPipe    = kernel32.NewProc("ConnectNamedPipe")
	procDisconnectNamedPipe = kernel32.NewProc("DisconnectNamedPipe")
	procGetClientProcessID  = kernel32.NewProc("GetNamedPipeClientProcessId")
	procOpenProcess         = kernel32.NewProc("OpenProcess")
	procProcessIDToSession  = kernel32.NewProc("ProcessIdToSessionId")
	procGetProcessTimes     = kernel32.NewProc("GetProcessTimes")
	procQueryImageNameW     = kernel32.NewProc("QueryFullProcessImageNameW")
	procCloseHandle         = kernel32.NewProc("CloseHandle")
	procCreateFileW         = kernel32.NewProc("CreateFileW")
	procLocalFree           = kernel32.NewProc("LocalFree")

	procConvertSDDL         = advapi32.NewProc("ConvertStringSecurityDescriptorToSecurityDescriptorW")
	procOpenProcessToken    = advapi32.NewProc("OpenProcessToken")
	procGetTokenInformation = advapi32.NewProc("GetTokenInformation")
)

const (
	pipeAccessDuplex        = 0x00000003
	pipeTypeByte            = 0x00000000
	pipeReadModeByte        = 0x00000000
	pipeWait                = 0x00000000
	pipeRejectRemoteClients = 0x00000008
	errorPipeConnected      = 535
	processQueryLimitedInfo = 0x1000
	tokenQuery              = 0x0008
	tokenUser               = 1
	tokenGroups             = 2
	tokenIntegrityLevel     = 25
	securityDescriptorRev1  = 1
	invalidHandle           = ^uintptr(0)
)

type securityAttributes struct {
	length             uint32
	securityDescriptor uintptr
	inheritHandle      int32
}

// pipeServer owns the live connection handles so a service stop can
// interrupt blocked accept/read calls instead of hanging SCM
// shutdown. It serves pipeInstances accept loops concurrently: the
// pipe was always created with maxInstances=4, but only one instance
// was ever created, so one held/stale session (previous GUI still
// tearing down after an upgrade) made every new connect fail busy
// or get closed without a receipt.
type pipeServer struct {
	cfg     config
	stop    <-chan struct{}
	runtime *helperRuntime

	mu      sync.Mutex
	handles map[uintptr]*sync.Once
	epoch   atomic.Uint64
}

const pipeInstances = 4

func serve(cfg config) error { return serveWithStop(cfg, nil) }

// serveWithStop serves until stop closes (nil stop = console mode,
// serve forever). Stopping interrupts the in-flight accept/session:
// a dummy self-connect unblocks ConnectNamedPipe, then the connection
// handle is disconnected/closed exactly once.
func serveWithStop(cfg config, stop <-chan struct{}) error {
	rt, reason := buildHelperRuntime(cfg)
	if rt == nil {
		return fmt.Errorf("helper runtime: %s", reason)
	}
	st := rt.provisioner.Status()
	fmt.Printf("engine session provisioned=%v device=%s killSwitchGate=%v note=%s\n",
		st.Provisioned, st.DeviceID, cfg.allowKillSwitch, reason)
	startupRecover(cfg, rt)
	ps := &pipeServer{cfg: cfg, stop: stop, runtime: rt, handles: map[uintptr]*sync.Once{}}
	if stop != nil {
		go func() {
			<-stop
			ps.interrupt()
		}()
	}
	var wg sync.WaitGroup
	for i := 0; i < pipeInstances; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for {
				if ps.stopped() {
					return
				}
				epoch := ps.epoch.Add(1)
				if err := ps.serveOne(epoch); err != nil {
					if ps.stopped() {
						return
					}
					// A failed connection (identity rejected, client
					// vanished) must not kill the helper; log and
					// accept the next one. serviceLog, not stdout:
					// a LocalSystem service has no console, and the
					// rejection reason is exactly what was missing
					// when Yi hit IPC_UNAUTHORIZED after upgrading.
					serviceLog("connection epoch=%d ended: %v", epoch, err)
					// A persistent create/accept failure must not
					// busy-spin the service or flood the log.
					time.Sleep(250 * time.Millisecond)
				}
			}
		}()
	}
	wg.Wait()
	return nil
}

func (ps *pipeServer) stopped() bool {
	if ps.stop == nil {
		return false
	}
	select {
	case <-ps.stop:
		return true
	default:
		return false
	}
}

func (ps *pipeServer) interrupt() {
	// Unblock pending ConnectNamedPipe calls first (dummy clients;
	// rejected by the stopped check / SID binding), then tear every
	// live handle down.
	for i := 0; i < pipeInstances; i++ {
		if name, err := syscall.UTF16PtrFromString(`\\.\pipe\` + ps.cfg.pipeName); err == nil {
			const genericReadWrite = 0xC0000000
			const openExisting = 3
			h, _, _ := procCreateFileW.Call(uintptr(unsafe.Pointer(name)),
				genericReadWrite, 0, 0, openExisting, 0, 0)
			if h != invalidHandle && h != 0 {
				procCloseHandle.Call(h)
			}
		}
	}
	ps.mu.Lock()
	handles := make(map[uintptr]*sync.Once, len(ps.handles))
	for h, once := range ps.handles {
		handles[h] = once
	}
	ps.mu.Unlock()
	for handle, once := range handles {
		once.Do(func() {
			procDisconnectNamedPipe.Call(handle)
			procCloseHandle.Call(handle)
		})
	}
}

func (ps *pipeServer) serveOne(epoch uint64) error {
	cfg := ps.cfg
	handle, err := createPipe(cfg)
	if err != nil {
		return err
	}
	once := &sync.Once{}
	ps.mu.Lock()
	ps.handles[handle] = once
	ps.mu.Unlock()
	defer func() {
		once.Do(func() { procCloseHandle.Call(handle) })
		ps.mu.Lock()
		delete(ps.handles, handle)
		ps.mu.Unlock()
	}()
	fmt.Printf("pipe ready name=%s sddl=%s epoch=%d\n", cfg.pipeName, cfg.sddl, epoch)
	if cfg.allowNetworkLogon {
		fmt.Printf("dev mode: DACL NETWORK deny dropped (FLYLINK_PIPE_ALLOW_NETWORK_LOGON=1); not production posture\n")
	}

	r, _, callErr := procConnectNamedPipe.Call(handle, 0)
	if r == 0 {
		if errno, ok := callErr.(syscall.Errno); !ok || uintptr(errno) != errorPipeConnected {
			return fmt.Errorf("ConnectNamedPipe: %w", callErr)
		}
	}
	defer procDisconnectNamedPipe.Call(handle)
	if ps.stopped() {
		return fmt.Errorf("stopping")
	}

	ident := collectIdentity(handle)
	fmt.Printf("client connected epoch=%d pid=%d sid=%s session=%d integrity=%s image=%s\n",
		epoch, ident.PID, ident.SID, ident.SessionID, ident.Integrity, ident.ImagePath)
	if ident.SID == "" || ident.SID != cfg.userSID {
		// No SIDs in the log: the mismatch class is the evidence.
		return fmt.Errorf("client SID does not match pipe user SID (rejected)")
	}
	if cfg.requireIdentity {
		if code := ident.Authorize(cfg.installDir, cfg.expectedSigner, cfg.userSID, cfg.expectedSession); code != "" {
			return fmt.Errorf("client identity rejected: %s", code)
		}
	} else {
		fmt.Printf("dev mode: full identity matrix not enforced (FLYLINK_REQUIRE_CLIENT_IDENTITY unset); SID binding enforced\n")
	}

	server := ipc.NewServer(epoch, ident, os.Getpid())
	server.SetEngine(ps.runtime.manager)
	server.SetProvisioner(ps.runtime.provisioner)
	server.SetUpdater(ps.runtime.updater)
	server.SetBinariesReporter(func() map[string]any {
		return ps.runtime.paths.binariesReport(ps.cfg)
	})
	defer server.Disconnect()
	file := os.NewFile(handle, cfg.pipeName)
	// os.NewFile takes ownership semantics for Close; we close the raw
	// handle ourselves above, so only use file for Read/Write here.
	reader := bufio.NewReaderSize(file, 4096)
	for {
		line, err := readFrame(reader)
		if err != nil {
			return fmt.Errorf("read: %w", err)
		}
		resp, disconnect := server.Handle(line)
		out, _ := json.Marshal(resp)
		if _, err := file.Write(append(out, '\n')); err != nil {
			return fmt.Errorf("write: %w", err)
		}
		if disconnect {
			return fmt.Errorf("protocol disconnect after %s", resp.Type)
		}
	}
}

func createPipe(cfg config) (uintptr, error) {
	name, err := syscall.UTF16PtrFromString(`\\.\pipe\` + cfg.pipeName)
	if err != nil {
		return 0, err
	}
	sddl, err := syscall.UTF16PtrFromString(cfg.sddl)
	if err != nil {
		return 0, err
	}
	var sd uintptr
	r, _, callErr := procConvertSDDL.Call(
		uintptr(unsafe.Pointer(sddl)), securityDescriptorRev1,
		uintptr(unsafe.Pointer(&sd)), 0,
	)
	if r == 0 {
		return 0, fmt.Errorf("ConvertStringSecurityDescriptor: %w", callErr)
	}
	defer procLocalFree.Call(sd)
	sa := securityAttributes{
		length:             uint32(unsafe.Sizeof(securityAttributes{})),
		securityDescriptor: sd,
	}
	handle, _, callErr := procCreateNamedPipeW.Call(
		uintptr(unsafe.Pointer(name)),
		pipeAccessDuplex,
		pipeTypeByte|pipeReadModeByte|pipeWait|pipeRejectRemoteClients,
		4, // max instances; we serve one connection at a time
		ipc.MaxMessageBytes, ipc.MaxMessageBytes,
		0,
		uintptr(unsafe.Pointer(&sa)),
	)
	if handle == invalidHandle {
		return 0, fmt.Errorf("CreateNamedPipe: %w", callErr)
	}
	return handle, nil
}

// readFrame reads one newline-delimited frame with the contract size cap.
// An over-cap line is truncated to cap+1 bytes so Server.Handle produces
// the IPC_MESSAGE_TOO_LARGE receipt and disconnects.
func readFrame(reader *bufio.Reader) ([]byte, error) {
	var buf []byte
	for {
		b, err := reader.ReadByte()
		if err != nil {
			return nil, err
		}
		if b == '\n' {
			return buf, nil
		}
		if len(buf) <= ipc.MaxMessageBytes {
			buf = append(buf, b)
		}
	}
}

func collectIdentity(pipe uintptr) ipc.Identity {
	var ident ipc.Identity
	var pid uint32
	if r, _, _ := procGetClientProcessID.Call(pipe, uintptr(unsafe.Pointer(&pid))); r == 0 || pid == 0 {
		return ident
	}
	ident.PID = int(pid)
	var session uint32
	if r, _, _ := procProcessIDToSession.Call(uintptr(pid), uintptr(unsafe.Pointer(&session))); r != 0 {
		ident.SessionID = int(session)
	}
	proc, _, _ := procOpenProcess.Call(processQueryLimitedInfo, 0, uintptr(pid))
	if proc == 0 {
		return ident
	}
	defer procCloseHandle.Call(proc)

	// Creation time (FILETIME -> unix nano) binds PID against reuse.
	var creation, exit, kernel, user syscall.Filetime
	if r, _, _ := procGetProcessTimes.Call(proc,
		uintptr(unsafe.Pointer(&creation)), uintptr(unsafe.Pointer(&exit)),
		uintptr(unsafe.Pointer(&kernel)), uintptr(unsafe.Pointer(&user))); r != 0 {
		ident.ProcCreateUnixNano = creation.Nanoseconds()
	}
	// Image path.
	buf := make([]uint16, 1024)
	size := uint32(len(buf))
	if r, _, _ := procQueryImageNameW.Call(proc, 0,
		uintptr(unsafe.Pointer(&buf[0])), uintptr(unsafe.Pointer(&size))); r != 0 {
		ident.ImagePath = syscall.UTF16ToString(buf[:size])
	}
	// Token: user SID + integrity level.
	var token uintptr
	if r, _, _ := procOpenProcessToken.Call(proc, tokenQuery, uintptr(unsafe.Pointer(&token))); r == 0 {
		return ident
	}
	defer procCloseHandle.Call(token)
	if sid, _, ok := tokenSID(token, tokenUser); ok {
		ident.SID = sid
	}
	if _, rid, ok := tokenSID(token, tokenIntegrityLevel); ok {
		ident.Integrity = integrityName(rid)
	}
	ident.NetworkLogon = tokenHasGroup(token, "S-1-5-2") // NT AUTHORITY\\NETWORK
	return ident
}

// tokenSID reads a TOKEN_USER / TOKEN_MANDATORY_LABEL buffer and parses
// the embedded SID in pure Go (no ConvertSidToStringSid round-trip):
// SID = Revision(1) SubAuthorityCount(1) IdentifierAuthority(6, BE)
// SubAuthority[count] (uint32 LE each). Returns canonical S-... string
// and the last sub-authority (RID / integrity level).
func tokenSID(token uintptr, class uint32) (string, uint32, bool) {
	var needed uint32
	procGetTokenInformation.Call(token, uintptr(class), 0, 0, uintptr(unsafe.Pointer(&needed)))
	if needed == 0 {
		return "", 0, false
	}
	buf := make([]byte, needed)
	if r, _, _ := procGetTokenInformation.Call(token, uintptr(class),
		uintptr(unsafe.Pointer(&buf[0])), uintptr(needed),
		uintptr(unsafe.Pointer(&needed))); r == 0 {
		return "", 0, false
	}
	// First field of both structs is SID_AND_ATTRIBUTES { Sid, Attributes };
	// the SID itself lives inside this same buffer.
	sidPtr := *(*uintptr)(unsafe.Pointer(&buf[0]))
	base := uintptr(unsafe.Pointer(&buf[0]))
	if sidPtr < base || sidPtr >= base+uintptr(len(buf)) {
		return "", 0, false
	}
	return parseSID(buf[sidPtr-base:])
}

func parseSID(b []byte) (string, uint32, bool) {
	if len(b) < 8 {
		return "", 0, false
	}
	revision := b[0]
	count := int(b[1])
	if len(b) < 8+4*count {
		return "", 0, false
	}
	var authority uint64
	for i := 0; i < 6; i++ {
		authority = authority<<8 | uint64(b[2+i])
	}
	out := fmt.Sprintf("S-%d-%d", revision, authority)
	var rid uint32
	for i := 0; i < count; i++ {
		off := 8 + 4*i
		v := uint32(b[off]) | uint32(b[off+1])<<8 | uint32(b[off+2])<<16 | uint32(b[off+3])<<24
		out += fmt.Sprintf("-%d", v)
		rid = v
	}
	return out, rid, true
}

func integrityName(rid uint32) string {
	switch {
	case rid >= 0x4000:
		return "System"
	case rid >= 0x3000:
		return "High"
	case rid >= 0x2000:
		return "Medium"
	default:
		return "Low"
	}
}

// tokenHasGroup reports whether the token's group list contains wantSID.
// TOKEN_GROUPS layout: GroupCount uint32 (+4 padding on 64-bit), then
// SID_AND_ATTRIBUTES entries { Sid ptr, Attributes uint32 (+padding) }.
func tokenHasGroup(token uintptr, wantSID string) bool {
	var needed uint32
	procGetTokenInformation.Call(token, tokenGroups, 0, 0, uintptr(unsafe.Pointer(&needed)))
	if needed == 0 {
		return false
	}
	buf := make([]byte, needed)
	if r, _, _ := procGetTokenInformation.Call(token, tokenGroups,
		uintptr(unsafe.Pointer(&buf[0])), uintptr(needed),
		uintptr(unsafe.Pointer(&needed))); r == 0 {
		return false
	}
	if len(buf) < 8 {
		return false
	}
	count := int(uint32(buf[0]) | uint32(buf[1])<<8 | uint32(buf[2])<<16 | uint32(buf[3])<<24)
	base := uintptr(unsafe.Pointer(&buf[0]))
	entrySize := unsafe.Sizeof(uintptr(0)) + 8 // ptr + attributes + padding
	for i := 0; i < count; i++ {
		off := 8 + i*int(entrySize)
		if off+8 > len(buf) {
			break
		}
		sidPtr := *(*uintptr)(unsafe.Pointer(&buf[off]))
		if sidPtr < base || sidPtr >= base+uintptr(len(buf)) {
			continue
		}
		if sid, _, ok := parseSID(buf[sidPtr-base:]); ok && sid == wantSID {
			return true
		}
	}
	return false
}
