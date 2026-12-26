package nettx

import (
	"context"
	"errors"
	"net/netip"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
)

type fakeBackend struct {
	calls   []string
	failOn  string // substring of a call label that should fail once
	failed  bool
	dnsPrev []netip.Addr
	// dnsApplyErr simulates SetDNS apply failing after the set
	// landed (readback mismatch): previous is returned with error.
	dnsApplyErr bool
	// dnsRevertErr makes the revert/restore SetDNS fail.
	dnsRevertErr bool
	// ksErr simulates a WFP backend that cannot arm (non-amd64).
	ksErr error
}

func (f *fakeBackend) record(label string) error {
	f.calls = append(f.calls, label)
	if f.failOn != "" && !f.failed && strings.Contains(label, f.failOn) {
		f.failed = true
		return errors.New("injected failure: " + label)
	}
	return nil
}

func (f *fakeBackend) AddRoute(_ context.Context, r Route) error {
	return f.record("add " + r.Dst.String())
}
func (f *fakeBackend) DeleteRoute(_ context.Context, r Route) error {
	return f.record("del " + r.Dst.String())
}
func (f *fakeBackend) SetDNS(_ context.Context, ifIndex int, servers []netip.Addr, apply bool) ([]netip.Addr, error) {
	label := "dns"
	for _, s := range servers {
		label += " " + s.String()
	}
	if err := f.record(label); err != nil {
		return nil, err
	}
	if apply && f.dnsApplyErr {
		// Set landed, readback mismatched: previous + error.
		f.dnsPrev = servers
		return []netip.Addr{netip.MustParseAddr("192.168.1.53")},
			errors.New("injected DNS readback mismatch")
	}
	if !apply && f.dnsRevertErr {
		return nil, errors.New("injected DNS restore failure")
	}
	prev := f.dnsPrev
	f.dnsPrev = servers
	return prev, nil
}
func (f *fakeBackend) EnableKillSwitch(context.Context, KillSwitch) error {
	if err := f.record("ks on"); err != nil {
		return err
	}
	return f.ksErr
}
func (f *fakeBackend) DisableKillSwitch(context.Context) error {
	return f.record("ks off")
}

func testPlan() Plan {
	return BuildPlan(
		netip.MustParseAddr("203.0.113.10"), netip.MustParseAddr("192.168.1.1"), 7,
		netip.MustParseAddr("10.8.0.1"), netip.Addr{}, 42,
		[]netip.Addr{netip.MustParseAddr("10.8.0.53")}, true, true)
}

func TestApplyOrderAndRevertOrder(t *testing.T) {
	b := &fakeBackend{dnsPrev: []netip.Addr{netip.MustParseAddr("192.168.1.1")}}
	tx, err := New(b, nil, testPlan())
	if err != nil {
		t.Fatal(err)
	}
	if err := tx.Apply(context.Background()); err != nil {
		t.Fatal(err)
	}
	wantApply := []string{
		"add 203.0.113.10/32", "add 0.0.0.0/1", "add 128.0.0.0/1",
		"dns 10.8.0.53", "ks on",
	}
	if strings.Join(b.calls, "|") != strings.Join(wantApply, "|") {
		t.Fatalf("apply order = %v, want %v", b.calls, wantApply)
	}
	b.calls = nil
	if err := tx.Revert(context.Background()); err != nil {
		t.Fatal(err)
	}
	wantRevert := []string{
		"ks off", "dns 192.168.1.1",
		"del 128.0.0.0/1", "del 0.0.0.0/1", "del 203.0.113.10/32",
	}
	if strings.Join(b.calls, "|") != strings.Join(wantRevert, "|") {
		t.Fatalf("revert order = %v, want %v", b.calls, wantRevert)
	}
	// Revert is idempotent: a second call touches nothing.
	b.calls = nil
	if err := tx.Revert(context.Background()); err != nil {
		t.Fatal(err)
	}
	if len(b.calls) != 0 {
		t.Fatalf("second revert made calls: %v", b.calls)
	}
}

func TestApplyFailureRollsBack(t *testing.T) {
	for _, failOn := range []string{"add 203", "add 128", "dns", "ks on"} {
		b := &fakeBackend{failOn: failOn,
			dnsPrev: []netip.Addr{netip.MustParseAddr("192.168.1.1")}}
		tx, err := New(b, nil, testPlan())
		if err != nil {
			t.Fatal(err)
		}
		if err := tx.Apply(context.Background()); err == nil {
			t.Fatalf("failOn %q: Apply succeeded, want error", failOn)
		}
		// After rollback nothing may remain applied: a fresh Revert is a
		// no-op and the bypass route delete was attempted whenever the
		// bypass add was attempted.
		before := len(b.calls)
		if err := tx.Revert(context.Background()); err != nil {
			t.Fatalf("failOn %q: revert after rollback: %v", failOn, err)
		}
		if len(b.calls) != before {
			t.Fatalf("failOn %q: rollback left state, extra calls %v", failOn, b.calls[before:])
		}
		joined := strings.Join(b.calls, "|")
		if !strings.Contains(joined, "del 203.0.113.10/32") {
			t.Fatalf("failOn %q: bypass route not rolled back: %v", failOn, b.calls)
		}
	}
}

func TestValidateRejectsUnsafePlans(t *testing.T) {
	cases := map[string]func(*Plan){
		"missing bypass":   func(p *Plan) { p.Bypass = nil },
		"bypass not host":  func(p *Plan) { p.Bypass.Dst = netip.MustParsePrefix("203.0.113.0/24") },
		"bypass on tunnel": func(p *Plan) { p.Bypass.IfIndex = 42 },
		"kill switch cuts endpoint": func(p *Plan) {
			p.KillSwitch.AllowEndpoint = netip.MustParseAddr("198.51.100.1")
		},
		"loopback DNS": func(p *Plan) {
			p.DNSServers = []netip.Addr{netip.MustParseAddr("127.0.0.1")}
		},
		"duplicate route": func(p *Plan) {
			p.TunnelRoutes = append(p.TunnelRoutes, p.TunnelRoutes[0])
		},
		"unmasked route": func(p *Plan) {
			p.TunnelRoutes[0].Dst = netip.MustParsePrefix("0.0.0.1/1")
		},
		"no tunnel routes": func(p *Plan) { p.TunnelRoutes = nil },
	}
	for name, mutate := range cases {
		p := testPlan()
		mutate(&p)
		if err := p.Validate(); err == nil {
			t.Errorf("%s: Validate succeeded, want error", name)
		}
	}
	if err := testPlan().Validate(); err != nil {
		t.Errorf("standard plan should validate: %v", err)
	}
}

func TestBuildPlanIPv6(t *testing.T) {
	p := BuildPlan(netip.MustParseAddr("2001:db8::1"), netip.MustParseAddr("fe80::1"), 7,
		netip.MustParseAddr("10.8.0.1"), netip.MustParseAddr("fd00::1"), 42, nil, false, true)
	if p.Bypass.Dst.String() != "2001:db8::1/128" {
		t.Fatalf("bypass = %s", p.Bypass.Dst)
	}
	if len(p.TunnelRoutes) != 4 {
		t.Fatalf("tunnel routes = %d, want 4", len(p.TunnelRoutes))
	}
	if err := p.Validate(); err != nil {
		t.Fatalf("dual-stack plan should validate: %v", err)
	}
}

func TestJournalAndRecover(t *testing.T) {
	dir := t.TempDir()
	journal := FileJournal{Path: filepath.Join(dir, "nettx.json")}
	b := &fakeBackend{dnsPrev: []netip.Addr{netip.MustParseAddr("192.168.1.1")}}
	tx, err := New(b, journal, testPlan())
	if err != nil {
		t.Fatal(err)
	}
	if err := tx.Apply(context.Background()); err != nil {
		t.Fatal(err)
	}
	info, err := os.Stat(journal.Path)
	if err != nil {
		t.Fatal(err)
	}
	// Unix permission bits do not exist on Windows; the journal file
	// there relies on the service data directory ACL instead.
	if runtime.GOOS != "windows" && info.Mode().Perm() != 0o600 {
		t.Fatalf("journal mode = %o, want 600", info.Mode().Perm())
	}
	// Simulate a crash: a fresh process recovers from the journal alone.
	b2 := &fakeBackend{}
	if err := Recover(context.Background(), b2, journal); err != nil {
		t.Fatal(err)
	}
	joined := strings.Join(b2.calls, "|")
	for _, want := range []string{"ks off", "dns 192.168.1.1", "del 0.0.0.0/1", "del 203.0.113.10/32"} {
		if !strings.Contains(joined, want) {
			t.Errorf("recover calls %v missing %q", b2.calls, want)
		}
	}
	if _, err := os.Stat(journal.Path); !os.IsNotExist(err) {
		t.Fatalf("journal not cleared after recover: %v", err)
	}
	// Recover with no journal is a no-op.
	if err := Recover(context.Background(), b2, journal); err != nil {
		t.Fatal(err)
	}
}

func TestRecoverRejectsCorruptJournal(t *testing.T) {
	dir := t.TempDir()
	journal := FileJournal{Path: filepath.Join(dir, "nettx.json")}
	if err := os.WriteFile(journal.Path, []byte("{nope"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := Recover(context.Background(), &fakeBackend{}, journal); err == nil {
		t.Fatal("corrupt journal must error, not silently pass")
	}
}

// DNS guard is armed for every connection while the ops WFP gate
// is open, user kill switch or not: BuildPlan carries it, Apply
// installs the WFP plan, Revert removes it.
func TestDNSGuardArmedWithoutKillSwitch(t *testing.T) {
	plan := BuildPlan(
		netip.MustParseAddr("203.0.113.10"), netip.MustParseAddr("192.168.1.1"), 7,
		netip.MustParseAddr("10.8.0.1"), netip.Addr{}, 42,
		[]netip.Addr{netip.MustParseAddr("1.1.1.1")}, false, true)
	if plan.KillSwitch.Enabled {
		t.Fatal("kill switch must stay off when not requested")
	}
	if !plan.KillSwitch.DNSGuard || !plan.KillSwitch.Armed() {
		t.Fatal("DNS guard must be armed while the ops gate is open")
	}
	b := &fakeBackend{}
	tx, err := New(b, nil, plan)
	if err != nil {
		t.Fatal(err)
	}
	if err := tx.Apply(context.Background()); err != nil {
		t.Fatal(err)
	}
	found := false
	for _, c := range b.calls {
		if c == "ks on" {
			found = true
		}
	}
	if !found {
		t.Fatalf("apply did not install WFP plan: %v", b.calls)
	}
	b.calls = nil
	if err := tx.Revert(context.Background()); err != nil {
		t.Fatal(err)
	}
	found = false
	for _, c := range b.calls {
		if c == "ks off" {
			found = true
		}
	}
	if !found {
		t.Fatalf("revert did not remove WFP plan: %v", b.calls)
	}
}

// Ops gate closed (FLYLINK_ALLOW_KILL_SWITCH=0): the plan arms no
// WFP at all, so even a backend that cannot arm WFP (Windows
// non-amd64, ErrKillSwitchUnsupported) connects — explicitly
// unguarded, as before the guard existed. Gate open on such a
// backend fails closed and rolls back.
func TestDNSGuardOpsGateOffInstallsNoWFP(t *testing.T) {
	mk := func(dnsGuard bool) Plan {
		return BuildPlan(
			netip.MustParseAddr("203.0.113.10"), netip.MustParseAddr("192.168.1.1"), 7,
			netip.MustParseAddr("10.8.0.1"), netip.Addr{}, 42,
			[]netip.Addr{netip.MustParseAddr("1.1.1.1")}, false, dnsGuard)
	}
	plan := mk(false)
	if plan.KillSwitch.DNSGuard || plan.KillSwitch.Armed() {
		t.Fatal("ops gate closed must arm no WFP (guard included)")
	}
	b := &fakeBackend{ksErr: ErrKillSwitchUnsupported}
	tx, err := New(b, nil, plan)
	if err != nil {
		t.Fatal(err)
	}
	if err := tx.Apply(context.Background()); err != nil {
		t.Fatalf("gate-closed plan must connect without WFP: %v", err)
	}
	if err := tx.Revert(context.Background()); err != nil {
		t.Fatal(err)
	}
	for _, c := range b.calls {
		if c == "ks on" || c == "ks off" {
			t.Fatalf("gate-closed plan touched WFP: %v", b.calls)
		}
	}
	// Same unsupported backend, gate open: fail closed + rollback.
	b2 := &fakeBackend{ksErr: ErrKillSwitchUnsupported}
	tx2, err := New(b2, nil, mk(true))
	if err != nil {
		t.Fatal(err)
	}
	if err := tx2.Apply(context.Background()); !errors.Is(err, ErrKillSwitchUnsupported) {
		t.Fatalf("gate-open unsupported backend must fail closed, got %v", err)
	}
	if !strings.Contains(strings.Join(b2.calls, "|"), "del 203.0.113.10/32") {
		t.Fatalf("fail-closed apply did not roll back: %v", b2.calls)
	}
}

// B1 readback failure: SetDNS returns previous+error, nettx saves
// it, and rollback restores the exact original static DNS — not
// DHCP (bare "dns" with no servers).
func TestDNSReadbackFailureRollsBackToPrevious(t *testing.T) {
	b := &fakeBackend{dnsApplyErr: true}
	tx, err := New(b, nil, testPlan())
	if err != nil {
		t.Fatal(err)
	}
	if err := tx.Apply(context.Background()); err == nil {
		t.Fatal("readback mismatch must fail Apply")
	}
	joined := strings.Join(b.calls, "|")
	if !strings.Contains(joined, "dns 192.168.1.53") {
		t.Fatalf("rollback did not restore original static DNS: %v", b.calls)
	}
	for _, c := range b.calls {
		if c == "dns" {
			t.Fatalf("rollback restored DHCP instead of original: %v", b.calls)
		}
	}
}

// Same failure with the rollback restore also failing: the journal
// left behind must carry PreviousDNS so Recover restores the exact
// original.
func TestDNSReadbackFailureJournalCarriesPrevious(t *testing.T) {
	dir := t.TempDir()
	journal := FileJournal{Path: filepath.Join(dir, "nettx.json")}
	b := &fakeBackend{dnsApplyErr: true, dnsRevertErr: true}
	tx, err := New(b, journal, testPlan())
	if err != nil {
		t.Fatal(err)
	}
	if err := tx.Apply(context.Background()); err == nil {
		t.Fatal("readback mismatch must fail Apply")
	}
	state, ok, err := journal.Load()
	if err != nil || !ok {
		t.Fatalf("journal after failed rollback: ok=%v err=%v", ok, err)
	}
	if len(state.PreviousDNS) != 1 || state.PreviousDNS[0].String() != "192.168.1.53" {
		t.Fatalf("journal PreviousDNS = %v, want [192.168.1.53]", state.PreviousDNS)
	}
	b2 := &fakeBackend{}
	if err := Recover(context.Background(), b2, journal); err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(strings.Join(b2.calls, "|"), "dns 192.168.1.53") {
		t.Fatalf("recover did not restore original static DNS: %v", b2.calls)
	}
}
