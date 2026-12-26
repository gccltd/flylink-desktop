//go:build windows

// nettx-probe: isolated real-machine evidence for the nettx Windows
// backend (routes + DNS, optionally the WFP kill switch). It creates
// one Wintun adapter, assigns a TEST-NET-style tunnel address,
// applies a full nettx transaction (endpoint bypass /32 via the
// original gateway, split-default tunnel routes, DNS on the TUN
// interface, WFP OFF unless FLYLINK_NETTX_KILL_SWITCH=1 — that
// opt-in arms both the kill switch and the DNS leak guard; without
// it the probe installs no WFP at all, mirroring the helper's ops
// gate FLYLINK_ALLOW_KILL_SWITCH=0),
// verifies every route and the DNS readback, then reverts and closes
// the adapter. With the kill switch on it also verifies the dynamic
// WFP session is held while applied and that no provider/sublayer
// residue remains after revert/recover; note the switch blocks
// outbound traffic except endpoint/TUN/loopback/DHCP/LAN while held,
// which can cut remote-control channels (e.g. overlay networks in
// 100.64/10 are not LAN) — run it only where losing the session for
// the hold window is acceptable and a local revert path exists.
//
// Modes (FLYLINK_NETTX_MODE):
//
//	apply   apply -> verify -> hold -> revert -> verify residue zero
//	crash   apply -> verify -> print APPLIED -> sleep (kill me)
//	recover nettx.Recover from the journal, no adapter (post-crash)
//
// Safety: the endpoint is a documentation address (default
// 203.0.113.1) and the hold is seconds; the split defaults briefly
// capture internet traffic into an adapter with no session, so run it
// only in an isolated window, never as a service. Requires admin and
// an official wintun.dll (WINTUN_DLL env or .\wintun.dll).
//
// Env: FLYLINK_NETTX_ORIG_GATEWAY / FLYLINK_NETTX_ORIG_IFINDEX (the
// physical default route, discovered by the harness script),
// FLYLINK_NETTX_ENDPOINT, FLYLINK_NETTX_JOURNAL, FLYLINK_NETTX_HOLD_MS,
// FLYLINK_NETTX_KILL_SWITCH (1 enables the WFP kill switch),
// FLYLINK_PROBE_ADAPTER.
package main

import (
	"context"
	"fmt"
	"net/netip"
	"os"
	"os/exec"
	"strconv"
	"strings"
	"syscall"
	"time"
	"unsafe"

	"flylink/windows-helper/internal/nettx"
)

const (
	tunAddr    = "10.255.0.2"
	tunMask    = "255.255.255.252"
	tunGateway = "10.255.0.1"
)

func fail(format string, args ...any) {
	fmt.Fprintf(os.Stderr, "nettx-probe: "+format+"\n", args...)
	os.Exit(1)
}

func envOr(key, def string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return def
}

func main() {
	if len(os.Args) > 1 {
		fail("no CLI args accepted; configuration is environment-only")
	}
	mode := envOr("FLYLINK_NETTX_MODE", "apply")
	journalPath := envOr("FLYLINK_NETTX_JOURNAL", "nettx-probe-journal.json")
	backend := nettx.WindowsBackend{}
	journal := nettx.FileJournal{Path: journalPath}
	ctx := context.Background()

	if mode == "recover" {
		if err := nettx.Recover(ctx, backend, journal); err != nil {
			fail("recover: %v", err)
		}
		verifyKillSwitchResidueZero()
		fmt.Println("RECOVER-OK journal cleared, residue reverted")
		return
	}
	if mode != "apply" && mode != "crash" {
		fail("unknown FLYLINK_NETTX_MODE %q", mode)
	}

	endpoint, err := netip.ParseAddr(envOr("FLYLINK_NETTX_ENDPOINT", "203.0.113.1"))
	if err != nil {
		fail("endpoint: %v", err)
	}
	origGateway, err := netip.ParseAddr(os.Getenv("FLYLINK_NETTX_ORIG_GATEWAY"))
	if err != nil {
		fail("FLYLINK_NETTX_ORIG_GATEWAY required (physical default gateway): %v", err)
	}
	origIfIndex, err := strconv.Atoi(os.Getenv("FLYLINK_NETTX_ORIG_IFINDEX"))
	if err != nil || origIfIndex <= 0 {
		fail("FLYLINK_NETTX_ORIG_IFINDEX required (physical interface index)")
	}
	holdMs := 3000
	if v := os.Getenv("FLYLINK_NETTX_HOLD_MS"); v != "" {
		if holdMs, err = strconv.Atoi(v); err != nil || holdMs < 0 || holdMs > 60000 {
			fail("invalid FLYLINK_NETTX_HOLD_MS")
		}
	}
	killSwitch := os.Getenv("FLYLINK_NETTX_KILL_SWITCH") == "1"
	adapterName := envOr("FLYLINK_PROBE_ADAPTER", "FlyLinkTxProbe")

	handle, luid, closeAdapter := createAdapter(adapterName)
	defer closeAdapter()
	tunIfIndex, err := nettx.InterfaceIndexFromLUID(luid)
	if err != nil {
		fail("adapter ifIndex: %v", err)
	}
	fmt.Printf("adapter created name=%s luid=%d ifIndex=%d\n", adapterName, luid, tunIfIndex)
	_ = handle

	assignAddress(adapterName)

	plan := nettx.BuildPlan(endpoint, origGateway, origIfIndex,
		netip.MustParseAddr(tunGateway), netip.Addr{}, tunIfIndex,
		[]netip.Addr{netip.MustParseAddr("1.1.1.1")}, killSwitch, killSwitch)
	tx, err := nettx.New(backend, journal, plan)
	if err != nil {
		fail("plan: %v", err)
	}
	if err := tx.Apply(ctx); err != nil {
		fail("apply: %v", err)
	}
	verify(backend, plan, true)
	if killSwitch {
		if !nettx.KillSwitchActive() {
			fail("kill switch session not held after apply")
		}
		residue, err := nettx.KillSwitchResidue()
		if err != nil || !residue {
			fail("kill switch residue check while applied: residue=%v err=%v", residue, err)
		}
		fmt.Println("kill switch active, provider/sublayer present in BFE")
	}
	fmt.Println("APPLIED routes+dns verified")

	if mode == "crash" {
		fmt.Println("CRASH-MODE holding; kill this process, then run recover")
		time.Sleep(10 * time.Minute)
		return
	}

	time.Sleep(time.Duration(holdMs) * time.Millisecond)
	if err := tx.Revert(ctx); err != nil {
		fail("revert: %v", err)
	}
	verify(backend, plan, false)
	if killSwitch {
		if nettx.KillSwitchActive() {
			fail("kill switch session still held after revert")
		}
		verifyKillSwitchResidueZero()
	}
	if _, err := os.Stat(journalPath); !os.IsNotExist(err) {
		fail("journal still present after revert: %v", err)
	}
	fmt.Println("REVERTED residue zero, journal cleared")
}

// verifyKillSwitchResidueZero fails unless BFE holds no kill switch
// provider/sublayer. An indeterminate check is a failure, not a pass.
func verifyKillSwitchResidueZero() {
	residue, err := nettx.KillSwitchResidue()
	if err != nil {
		fail("kill switch residue check: %v", err)
	}
	if residue {
		fail("kill switch provider/sublayer residue remains in BFE")
	}
	fmt.Println("kill switch residue zero (provider/sublayer absent)")
}

// verify checks every plan route's presence/absence and the TUN DNS.
func verify(backend nettx.WindowsBackend, plan nettx.Plan, applied bool) {
	routes := append([]nettx.Route{*plan.Bypass}, plan.TunnelRoutes...)
	for _, r := range routes {
		exists, err := backend.RouteExists(r)
		if err != nil {
			fail("route check %s: %v", r, err)
		}
		if exists != applied {
			fail("route %s exists=%v, want %v", r, exists, applied)
		}
		fmt.Printf("route %s exists=%v\n", r, exists)
	}
	dns, err := backend.GetDNS(plan.DNSIfIndex)
	if err != nil {
		fail("dns readback: %v", err)
	}
	fmt.Printf("tun dns=%s\n", nettx.FormatDNSList(dns))
	if applied && nettx.FormatDNSList(dns) != "1.1.1.1" {
		fail("tun dns = %q, want 1.1.1.1", nettx.FormatDNSList(dns))
	}
	if !applied && len(dns) != 0 {
		fail("tun dns after revert = %v, want empty (DHCP)", dns)
	}
}

func assignAddress(adapterName string) {
	cmd := exec.Command("netsh", "interface", "ipv4", "set", "address",
		"name="+adapterName, "static", tunAddr, tunMask)
	out, err := cmd.CombinedOutput()
	if err != nil {
		fail("assign %s to %s: %v: %s", tunAddr, adapterName, err, strings.TrimSpace(string(out)))
	}
	fmt.Printf("address assigned %s/%s\n", tunAddr, tunMask)
}

func createAdapter(name string) (uintptr, uint64, func()) {
	dllPath := envOr("WINTUN_DLL", "wintun.dll")
	dll, err := syscall.LoadDLL(dllPath)
	if err != nil {
		fmt.Fprintf(os.Stderr, "load %s: %v\n", dllPath, err)
		os.Exit(3) // dll missing: no evidence claimed
	}
	create, err := dll.FindProc("WintunCreateAdapter")
	if err != nil {
		fail("WintunCreateAdapter: %v", err)
	}
	closeProc, err := dll.FindProc("WintunCloseAdapter")
	if err != nil {
		fail("WintunCloseAdapter: %v", err)
	}
	getLUID, err := dll.FindProc("WintunGetAdapterLUID")
	if err != nil {
		fail("WintunGetAdapterLUID: %v", err)
	}
	namePtr, _ := syscall.UTF16PtrFromString(name)
	typePtr, _ := syscall.UTF16PtrFromString("FlyLink")
	handle, _, callErr := create.Call(
		uintptr(unsafe.Pointer(namePtr)),
		uintptr(unsafe.Pointer(typePtr)),
		0)
	if handle == 0 {
		fail("WintunCreateAdapter(%s): %v", name, callErr)
	}
	var luid uint64
	getLUID.Call(handle, uintptr(unsafe.Pointer(&luid)))
	return handle, luid, func() {
		closeProc.Call(handle)
		fmt.Printf("adapter closed name=%s\n", name)
	}
}
