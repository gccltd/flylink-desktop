// Package wintun is the helper-owned Wintun data plane: adapter and
// session lifecycle over wintun.dll (Windows), packet receive/send,
// MTU enforcement, and stale-adapter cleanup. The packet pump logic is
// platform-neutral and unit-tested with fakes; the DLL binding is
// Windows-only and compile-verified, real-machine session traffic is
// not yet proven (see docs/HELPER-SESSION.md).
//
// Note on modes: stock Mihomo creates its own Wintun adapter via its
// TUN inbound (engine mode, the default session path). This package
// serves helper mode, where the helper owns the adapter/session and a
// PacketSink/Source pair must be wired to an engine that can consume
// raw packets; without one, Open refuses instead of faking a data
// plane.
package wintun

import (
	"context"
	"errors"
	"fmt"
	"sync/atomic"
)

// PacketDevice is one Wintun session's packet IO.
type PacketDevice interface {
	// Receive blocks until a packet arrives or the session closes.
	// The returned release func must be called after copying/using
	// the packet (Wintun ring buffer ownership).
	Receive() (packet []byte, release func(), err error)
	// Send injects one packet into the adapter.
	Send(packet []byte) error
	Close() error
}

// Stats counts pump outcomes; oversize drops are MTU enforcement.
type Stats struct {
	Received      atomic.Int64
	Forwarded     atomic.Int64
	Sent          atomic.Int64
	DroppedOversz atomic.Int64
	Errors        atomic.Int64
}

// ValidateMTU bounds a configured MTU.
func ValidateMTU(mtu int) error {
	if mtu < 576 || mtu > 9000 {
		return fmt.Errorf("wintun: mtu %d outside 576-9000", mtu)
	}
	return nil
}

// Pump moves packets device->sink and source->device until ctx ends
// or the device closes. Packets larger than mtu are dropped and
// counted, never truncated (truncation would corrupt IP packets).
func Pump(ctx context.Context, dev PacketDevice, mtu int,
	sink func([]byte) error, source <-chan []byte, stats *Stats) error {
	if err := ValidateMTU(mtu); err != nil {
		return err
	}
	if stats == nil {
		stats = &Stats{}
	}
	errCh := make(chan error, 2)
	// Outbound: source -> device.
	go func() {
		for {
			select {
			case <-ctx.Done():
				errCh <- nil
				return
			case pkt, ok := <-source:
				if !ok {
					errCh <- nil
					return
				}
				if len(pkt) > mtu {
					stats.DroppedOversz.Add(1)
					continue
				}
				if err := dev.Send(pkt); err != nil {
					stats.Errors.Add(1)
					errCh <- fmt.Errorf("wintun send: %w", err)
					return
				}
				stats.Sent.Add(1)
			}
		}
	}()
	// Inbound: device -> sink. Receive blocks; ctx cancellation is
	// honoured by the caller closing the device.
	go func() {
		for {
			pkt, release, err := dev.Receive()
			if err != nil {
				if errors.Is(err, context.Canceled) || ctx.Err() != nil {
					errCh <- nil
					return
				}
				stats.Errors.Add(1)
				errCh <- fmt.Errorf("wintun receive: %w", err)
				return
			}
			stats.Received.Add(1)
			if len(pkt) > mtu {
				stats.DroppedOversz.Add(1)
				release()
				continue
			}
			cp := append([]byte(nil), pkt...)
			release()
			if sink != nil {
				if err := sink(cp); err != nil {
					stats.Errors.Add(1)
					errCh <- fmt.Errorf("packet sink: %w", err)
					return
				}
			}
			stats.Forwarded.Add(1)
		}
	}()
	// First completion wins; the other goroutine is unblocked by the
	// caller closing the device / cancelling ctx (Device.Close does).
	return <-errCh
}
