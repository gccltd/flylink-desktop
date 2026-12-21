package wintun

import (
	"context"
	"errors"
	"sync"
	"testing"
	"time"
)

type fakeDevice struct {
	mu     sync.Mutex
	in     [][]byte
	sent   [][]byte
	closed chan struct{}
	once   sync.Once
}

func newFakeDevice(in [][]byte) *fakeDevice {
	return &fakeDevice{in: in, closed: make(chan struct{})}
}

func (f *fakeDevice) Receive() ([]byte, func(), error) {
	f.mu.Lock()
	if len(f.in) > 0 {
		pkt := f.in[0]
		f.in = f.in[1:]
		f.mu.Unlock()
		return pkt, func() {}, nil
	}
	f.mu.Unlock()
	<-f.closed
	return nil, nil, context.Canceled
}

func (f *fakeDevice) Send(pkt []byte) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.sent = append(f.sent, append([]byte(nil), pkt...))
	return nil
}

func (f *fakeDevice) Close() error {
	f.once.Do(func() { close(f.closed) })
	return nil
}

func TestPumpForwardsAndDropsOversize(t *testing.T) {
	dev := newFakeDevice([][]byte{
		[]byte("small-packet"),
		make([]byte, 2000), // oversize for MTU 1400
		[]byte("another"),
	})
	var mu sync.Mutex
	var got [][]byte
	sink := func(pkt []byte) error {
		mu.Lock()
		got = append(got, pkt)
		mu.Unlock()
		return nil
	}
	source := make(chan []byte, 4)
	source <- []byte("outbound")
	source <- make([]byte, 2000) // oversize outbound
	ctx, cancel := context.WithCancel(context.Background())
	stats := &Stats{}
	done := make(chan error, 1)
	go func() { done <- Pump(ctx, dev, 1400, sink, source, stats) }()

	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		mu.Lock()
		n := len(got)
		mu.Unlock()
		if n == 2 && stats.Sent.Load() == 1 && stats.DroppedOversz.Load() == 2 {
			break
		}
		time.Sleep(5 * time.Millisecond)
	}
	cancel()
	_ = dev.Close()
	select {
	case err := <-done:
		if err != nil && !errors.Is(err, context.Canceled) {
			t.Fatalf("pump err: %v", err)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("pump did not stop")
	}
	mu.Lock()
	defer mu.Unlock()
	if len(got) != 2 || string(got[0]) != "small-packet" || string(got[1]) != "another" {
		t.Fatalf("forwarded = %q", got)
	}
	if stats.DroppedOversz.Load() != 2 {
		t.Fatalf("oversize drops = %d, want 2 (MTU enforcement)", stats.DroppedOversz.Load())
	}
	if stats.Sent.Load() != 1 {
		t.Fatalf("sent = %d", stats.Sent.Load())
	}
}

func TestValidateMTU(t *testing.T) {
	for _, mtu := range []int{0, 100, 575, 9001} {
		if err := ValidateMTU(mtu); err == nil {
			t.Fatalf("mtu %d accepted", mtu)
		}
	}
	for _, mtu := range []int{576, 1400, 9000} {
		if err := ValidateMTU(mtu); err != nil {
			t.Fatalf("mtu %d rejected: %v", mtu, err)
		}
	}
}
