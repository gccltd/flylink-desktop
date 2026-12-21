package engine

import (
	"context"
	"net"
	"time"
)

// EngineTunDevice is the engine-mode TUN lifecycle: Mihomo's TUN
// inbound creates the Wintun adapter (device name pinned in the
// projection), the helper waits for the interface to appear and
// records its index for the route/DNS/kill-switch transaction. Close
// waits for the adapter to disappear after the process stops and
// reports residue if it does not. Interface lookup is injectable for
// isolation tests.
type EngineTunDevice struct {
	Lookup  func(name string) (int, error) // nil = net.InterfaceByName
	Timeout time.Duration                  // nil = 10s
	Poll    time.Duration                  // nil = 100ms

	name    string
	ifIndex int
}

func (d *EngineTunDevice) lookup(name string) (int, error) {
	if d.Lookup != nil {
		return d.Lookup(name)
	}
	iface, err := net.InterfaceByName(name)
	if err != nil {
		return 0, err
	}
	return iface.Index, nil
}

func (d *EngineTunDevice) Open(ctx context.Context, cfg TunConfig) (int, error) {
	timeout := d.Timeout
	if timeout == 0 {
		timeout = 10 * time.Second
	}
	poll := d.Poll
	if poll == 0 {
		poll = 100 * time.Millisecond
	}
	deadline := time.Now().Add(timeout)
	for {
		if idx, err := d.lookup(cfg.Name); err == nil && idx > 0 {
			d.name = cfg.Name
			d.ifIndex = idx
			return idx, nil
		}
		if time.Now().After(deadline) {
			return 0, failf(CatTunFailed, "tun interface %q did not appear within %s", cfg.Name, timeout)
		}
		select {
		case <-ctx.Done():
			return 0, failf(CatTunFailed, "waiting for tun %q: %v", cfg.Name, ctx.Err())
		case <-time.After(poll):
		}
	}
}

// Close verifies the adapter is gone (process stop removes it).
// A still-present adapter is residue and reported, never hidden.
func (d *EngineTunDevice) Close() error {
	if d.name == "" {
		return nil
	}
	timeout := d.Timeout
	if timeout == 0 {
		timeout = 10 * time.Second
	}
	poll := d.Poll
	if poll == 0 {
		poll = 100 * time.Millisecond
	}
	deadline := time.Now().Add(timeout)
	for {
		if _, err := d.lookup(d.name); err != nil {
			d.ifIndex = 0
			d.name = ""
			return nil
		}
		if time.Now().After(deadline) {
			return failf(CatTunFailed, "tun interface %q still present after engine stop (residue)", d.name)
		}
		time.Sleep(poll)
	}
}

func (d *EngineTunDevice) IfIndex() int { return d.ifIndex }

// InterfacePresent reports whether a named interface exists (residue
// checks at startup / in verification scripts).
func InterfacePresent(name string) bool {
	_, err := net.InterfaceByName(name)
	return err == nil
}
