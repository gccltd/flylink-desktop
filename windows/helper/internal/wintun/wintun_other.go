//go:build !windows

package wintun

import (
	"context"

	"flylink/windows-helper/internal/engine"
)

// Device is the non-Windows stub: builds everywhere, refuses honestly.
type Device struct {
	DLLPath      string
	PinnedSHA256 string
	Sink         func([]byte) error
	Source       <-chan []byte
	Log          func(string)
}

func (d *Device) Open(ctx context.Context, cfg engine.TunConfig) (int, error) {
	return 0, &engine.Error{Category: engine.CatTunFailed, Detail: "wintun requires Windows"}
}

func (d *Device) Close() error { return nil }
func (d *Device) IfIndex() int { return 0 }

// CleanupStaleAdapter is a no-op off Windows.
func CleanupStaleAdapter(dllPath, name string) error { return nil }

// SetMTU is unsupported off Windows.
func SetMTU(ifIndex int, ipv6 bool, mtu int) error {
	return &engine.Error{Category: engine.CatTunFailed, Detail: "wintun requires Windows"}
}
