//go:build windows

// wintun-probe: isolated adapter create/destroy evidence probe.
//
// It creates one Wintun adapter, reads its LUID, and closes it. It does
// NOT start a session, assign IP addresses, or touch routes/DNS, so it
// cannot affect production traffic. Requires administrator rights and an
// official wintun.dll (WINTUN_DLL env or .\wintun.dll next to the exe);
// the driver (wintun.sys) is installed by wintun.dll on first use if
// absent. Evidence procedure: docs/WINTUN-PROBE.md (adapter list before,
// during, after; residue must be zero).
package main

import (
	"fmt"
	"os"
	"syscall"
	"time"
	"unsafe"
)

func main() {
	if len(os.Args) > 1 {
		fmt.Fprintln(os.Stderr, "no CLI args accepted; use WINTUN_DLL / FLYLINK_PROBE_ADAPTER / FLYLINK_PROBE_HOLD_MS")
		os.Exit(2)
	}
	dllPath := os.Getenv("WINTUN_DLL")
	if dllPath == "" {
		dllPath = "wintun.dll"
	}
	adapterName := os.Getenv("FLYLINK_PROBE_ADAPTER")
	if adapterName == "" {
		adapterName = "FlyLinkProbe"
	}
	holdMs := 0
	if v := os.Getenv("FLYLINK_PROBE_HOLD_MS"); v != "" {
		if _, err := fmt.Sscanf(v, "%d", &holdMs); err != nil || holdMs < 0 || holdMs > 60000 {
			fmt.Fprintln(os.Stderr, "invalid FLYLINK_PROBE_HOLD_MS")
			os.Exit(2)
		}
	}

	dll, err := syscall.LoadDLL(dllPath)
	if err != nil {
		fmt.Fprintf(os.Stderr, "load %s: %v\n", dllPath, err)
		os.Exit(3) // distinct: dll missing, no evidence claimed
	}
	create, err := dll.FindProc("WintunCreateAdapter")
	if err != nil {
		fmt.Fprintln(os.Stderr, "WintunCreateAdapter:", err)
		os.Exit(3)
	}
	closeAdapter, err := dll.FindProc("WintunCloseAdapter")
	if err != nil {
		fmt.Fprintln(os.Stderr, "WintunCloseAdapter:", err)
		os.Exit(3)
	}
	getLUID, err := dll.FindProc("WintunGetAdapterLUID")
	if err != nil {
		fmt.Fprintln(os.Stderr, "WintunGetAdapterLUID:", err)
		os.Exit(3)
	}

	namePtr, _ := syscall.UTF16PtrFromString(adapterName)
	typePtr, _ := syscall.UTF16PtrFromString("FlyLink")
	handle, _, callErr := create.Call(
		uintptr(unsafe.Pointer(namePtr)),
		uintptr(unsafe.Pointer(typePtr)),
		0, // no requested GUID
	)
	if handle == 0 {
		fmt.Fprintf(os.Stderr, "WintunCreateAdapter(%s) failed: %v\n", adapterName, callErr)
		os.Exit(1)
	}
	var luid uint64
	getLUID.Call(handle, uintptr(unsafe.Pointer(&luid)))
	fmt.Printf("adapter created name=%s luid=%d\n", adapterName, luid)
	if holdMs > 0 {
		time.Sleep(time.Duration(holdMs) * time.Millisecond)
	}
	closeAdapter.Call(handle)
	fmt.Printf("adapter closed name=%s\n", adapterName)
}
