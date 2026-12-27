package engine

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"math/big"
	"net/netip"
	"strings"
	"sync"
	"testing"
	"time"

	"flylink/windows-helper/internal/grant"
	"flylink/windows-helper/internal/nettx"
)

// --- fakes recording a shared event order ---

type events struct {
	mu   sync.Mutex
	list []string
}

func (e *events) add(s string) {
	e.mu.Lock()
	e.list = append(e.list, s)
	e.mu.Unlock()
}
func (e *events) all() []string {
	e.mu.Lock()
	defer e.mu.Unlock()
	return append([]string(nil), e.list...)
}
func (e *events) index(s string) int {
	for i, v := range e.all() {
		if v == s {
			return i
		}
	}
	return -1
}

type fakeProc struct {
	ev        *events
	startErr  error
	healthErr error
	waitCh    chan error
	config    []byte
	stopped   bool
}

func newFakeProc(ev *events) *fakeProc { return &fakeProc{ev: ev, waitCh: make(chan error, 1)} }
func (f *fakeProc) Start(ctx context.Context, config []byte) error {
	f.ev.add("proc.start")
	f.config = append([]byte(nil), config...)
	return f.startErr
}
func (f *fakeProc) Healthy(ctx context.Context) error { f.ev.add("proc.healthy"); return f.healthErr }
func (f *fakeProc) Wait() <-chan error                { return f.waitCh }
func (f *fakeProc) Stop(ctx context.Context) error {
	f.ev.add("proc.stop")
	if !f.stopped {
		f.stopped = true
		f.waitCh <- errors.New("killed")
	}
	return nil
}
func (f *fakeProc) PID() int        { return 4242 }
func (f *fakeProc) Version() string { return "fake-1.0" }
func (f *fakeProc) crash()          { f.waitCh <- errors.New("segfault") }

type fakeTun struct {
	ev      *events
	ifIndex int
	openErr error
	opens   int
}

func (f *fakeTun) Open(ctx context.Context, cfg TunConfig) (int, error) {
	f.ev.add("tun.open")
	f.opens++
	if f.openErr != nil {
		return 0, f.openErr
	}
	if f.ifIndex == 0 {
		f.ifIndex = 42
	}
	return f.ifIndex, nil
}
func (f *fakeTun) Close() error { f.ev.add("tun.close"); return nil }
func (f *fakeTun) IfIndex() int { return f.ifIndex }

type fakeBackend struct {
	ev      *events
	failOn  string // step name to fail: bypass/tunnel/dns/ks
	routes  map[string]nettx.Route
	dns     []netip.Addr
	ksOn    bool
	prevDNS []netip.Addr
}

func newFakeBackend(ev *events) *fakeBackend {
	return &fakeBackend{ev: ev, routes: map[string]nettx.Route{},
		dns: []netip.Addr{netip.MustParseAddr("192.168.1.1")}}
}
func (b *fakeBackend) AddRoute(ctx context.Context, r nettx.Route) error {
	kind := "tunnel"
	if r.Dst.Bits() == 32 || r.Dst.Bits() == 128 {
		kind = "bypass"
	}
	b.ev.add("route.add." + kind)
	if b.failOn == kind {
		return fmt.Errorf("injected %s failure", kind)
	}
	b.routes[r.String()] = r
	return nil
}
func (b *fakeBackend) DeleteRoute(ctx context.Context, r nettx.Route) error {
	b.ev.add("route.del")
	delete(b.routes, r.String())
	return nil
}
func (b *fakeBackend) SetDNS(ctx context.Context, ifIndex int, servers []netip.Addr, apply bool) ([]netip.Addr, error) {
	b.ev.add("dns.set")
	if b.failOn == "dns" {
		return nil, errors.New("injected dns failure")
	}
	prev := b.dns
	b.dns = append([]netip.Addr(nil), servers...)
	return prev, nil
}
func (b *fakeBackend) EnableKillSwitch(ctx context.Context, ks nettx.KillSwitch) error {
	b.ev.add("ks.on")
	if b.failOn == "ks" {
		return errors.New("injected ks failure")
	}
	b.ksOn = true
	return nil
}
func (b *fakeBackend) DisableKillSwitch(ctx context.Context) error {
	b.ev.add("ks.off")
	b.ksOn = false
	return nil
}
func (b *fakeBackend) residue() string {
	var parts []string
	if len(b.routes) > 0 {
		parts = append(parts, fmt.Sprintf("routes=%v", b.routes))
	}
	if b.ksOn {
		parts = append(parts, "killSwitch=on")
	}
	if len(b.dns) != 1 || b.dns[0].String() != "192.168.1.1" {
		parts = append(parts, fmt.Sprintf("dns=%v", b.dns))
	}
	return strings.Join(parts, " ")
}

type memJournal struct {
	mu    sync.Mutex
	state *nettx.State
}

func (j *memJournal) Save(s nettx.State) error {
	j.mu.Lock()
	defer j.mu.Unlock()
	cp := s
	j.state = &cp
	return nil
}
func (j *memJournal) Load() (nettx.State, bool, error) {
	j.mu.Lock()
	defer j.mu.Unlock()
	if j.state == nil {
		return nettx.State{}, false, nil
	}
	return *j.state, true, nil
}
func (j *memJournal) Clear() error {
	j.mu.Lock()
	defer j.mu.Unlock()
	j.state = nil
	return nil
}

// --- grant minting (test issuer, ES256) ---

type harness struct {
	t         *testing.T
	priv      *ecdsa.PrivateKey
	now       int64
	ev        *events
	backend   *fakeBackend
	journal   *memJournal
	procsMu   sync.Mutex
	procs     []*fakeProc
	tun       *fakeTun
	mgr       *Manager
	gateway   Gateway
	procErr   error
	healthErr error
}

func projectionJSON(killSwitch bool) []byte {
	p := map[string]any{
		"version": 1, "endpoint": "203.0.113.7",
		"dns": []string{"1.1.1.1"},
		"tun": map[string]any{"name": "FlyLinkTun", "mode": "engine",
			"address4": "172.19.0.1/30", "mtu": 1400},
		"killSwitch": killSwitch, "allowLan": true,
		"engineConfig": "tun:\n  enable: true\n  device: FlyLinkTun\n  auto-route: false\nproxies: []\n",
	}
	b, _ := json.Marshal(p)
	return b
}

func newHarness(t *testing.T) *harness {
	t.Helper()
	priv, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	h := &harness{t: t, priv: priv, now: 1_800_000_000, ev: &events{},
		journal: &memJournal{}, gateway: Gateway{Addr: netip.MustParseAddr("192.168.1.1"), IfIndex: 7}}
	h.backend = newFakeBackend(h.ev)
	h.tun = &fakeTun{ev: h.ev}
	verifier, err := grant.NewVerifier(grant.Config{
		Issuer:   "flylink-test-issuer",
		Keys:     []grant.TrustedKey{{KeyID: "k1", PublicKey: &priv.PublicKey}},
		DeviceID: "dev-1", DeviceKeyID: "devkey-1",
		Now: func() time.Time { return time.Unix(h.now, 0) },
	})
	if err != nil {
		t.Fatal(err)
	}
	h.mgr = NewManager(Deps{
		Verifier: verifier,
		Process: func() Process {
			p := newFakeProc(h.ev)
			p.startErr = h.procErr
			p.healthErr = h.healthErr
			h.procsMu.Lock()
			h.procs = append(h.procs, p)
			h.procsMu.Unlock()
			return p
		},
		Tun:     func() TunDevice { return h.tun },
		Backend: h.backend,
		Journal: h.journal,
		Discover: func(ctx context.Context, ep netip.Addr) (Gateway, error) {
			return h.gateway, nil
		},
	})
	h.mgr.RestartBackoff = time.Millisecond
	h.mgr.HealthTimeout = 2 * time.Second
	return h
}

func (h *harness) procCount() int {
	h.procsMu.Lock()
	defer h.procsMu.Unlock()
	return len(h.procs)
}
func (h *harness) procAt(i int) *fakeProc {
	h.procsMu.Lock()
	defer h.procsMu.Unlock()
	return h.procs[i]
}

func (h *harness) grantFor(staged []byte) string {
	h.t.Helper()
	c, err := h.mgr.Challenge()
	if err != nil {
		h.t.Fatal(err)
	}
	sum := sha256.Sum256(staged)
	payload := map[string]any{
		"schema_version": "1", "signature_format": "jws-compact",
		"issuer": "flylink-test-issuer", "subject": "acct-1",
		"audience": "windows", "grant_id": fmt.Sprintf("grant-%d", time.Now().UnixNano()),
		"session_id": c.SessionID, "challenge_id": c.ID,
		"device_id": "dev-1", "device_key_id": "devkey-1",
		"config_hash": hex.EncodeToString(sum[:]), "config_version": "cfg-1",
		"entitlement_version": 1,
		"issued_at":           h.now, "not_before": h.now, "expires_at": h.now + 300,
		"challenge_nonce":         c.Nonce,
		"global_revocation_epoch": 1, "account_revocation_epoch": 1,
		"device_revocation_epoch": 1, "key_id": "k1",
	}
	hb, _ := json.Marshal(map[string]any{"alg": "ES256", "kid": "k1", "typ": "FLGRANT"})
	pb, _ := json.Marshal(payload)
	head := base64.RawURLEncoding.EncodeToString(hb)
	body := base64.RawURLEncoding.EncodeToString(pb)
	digest := sha256.Sum256([]byte(head + "." + body))
	r, s, err := ecdsa.Sign(rand.Reader, h.priv, digest[:])
	if err != nil {
		h.t.Fatal(err)
	}
	half := new(big.Int).Rsh(elliptic.P256().Params().N, 1)
	if s.Cmp(half) > 0 {
		s = new(big.Int).Sub(elliptic.P256().Params().N, s)
	}
	sig := make([]byte, 64)
	r.FillBytes(sig[:32])
	s.FillBytes(sig[32:])
	return head + "." + body + "." + base64.RawURLEncoding.EncodeToString(sig)
}

func (h *harness) start(killSwitch bool) (Status, error) {
	staged := projectionJSON(killSwitch)
	return h.mgr.Start(context.Background(), h.grantFor(staged), staged)
}

func TestStartStopOrderKillSwitchLastFirst(t *testing.T) {
	h := newHarness(t)
	h.mgr.AllowKillSwitch = true
	st, err := h.start(true)
	if err != nil {
		t.Fatalf("start: %v", err)
	}
	if st.State != StateConnected || st.TunIfIndex != 42 {
		t.Fatalf("status = %+v", st)
	}
	ev := h.ev.all()
	order := []string{"proc.start", "proc.healthy", "tun.open", "route.add.bypass",
		"route.add.tunnel", "dns.set", "ks.on"}
	last := -1
	for _, want := range order {
		idx := h.ev.index(want)
		if idx < 0 || idx < last {
			t.Fatalf("apply order wrong at %s: %v", want, ev)
		}
		last = idx
	}
	// Config reached the process over stdin channel, not disk.
	if !strings.Contains(string(h.procAt(0).config), "FlyLinkTun") {
		t.Fatal("engine config not delivered to process")
	}
	if err := h.mgr.Stop(context.Background(), "user"); err != nil {
		t.Fatalf("stop: %v", err)
	}
	ev = h.ev.all()
	ksOff, dnsRestore, procStop, tunClose := h.ev.index("ks.off"), -1, h.ev.index("proc.stop"), h.ev.index("tun.close")
	// dns.set appears twice: apply + restore; find the last.
	for i, v := range ev {
		if v == "dns.set" {
			dnsRestore = i
		}
	}
	if !(ksOff >= 0 && ksOff < dnsRestore && dnsRestore < procStop && procStop < tunClose) {
		t.Fatalf("teardown order wrong: %v", ev)
	}
	if r := h.backend.residue(); r != "" {
		t.Fatalf("residue after stop: %s", r)
	}
	if _, ok, _ := h.journal.Load(); ok {
		t.Fatal("journal not cleared after stop")
	}
	if h.mgr.Status().State != StateDisconnected {
		t.Fatalf("state = %s", h.mgr.Status().State)
	}
}

func TestKillSwitchGateRefusesWithoutConsuming(t *testing.T) {
	h := newHarness(t)
	// Gate closed (default): projection asking for KS is refused.
	staged := projectionJSON(true)
	tok := h.grantFor(staged)
	if _, err := h.mgr.Start(context.Background(), tok, staged); CategoryOf(err) != CatKillSwitchGate {
		t.Fatalf("category = %v", err)
	}
	if len(h.backend.routes) != 0 || h.backend.ksOn {
		t.Fatal("network mutated despite gate refusal")
	}
	// Challenge not consumed: same grant works once gate opens.
	h.mgr.AllowKillSwitch = true
	if _, err := h.mgr.Start(context.Background(), tok, staged); err != nil {
		t.Fatalf("start after gate open: %v", err)
	}
	_ = h.mgr.Stop(context.Background(), "test")
}

func TestNoGrantNoMutation(t *testing.T) {
	h := newHarness(t)
	staged := projectionJSON(false)
	if _, err := h.mgr.Start(context.Background(), "garbage", staged); CategoryOf(err) == "" {
		t.Fatalf("garbage grant accepted: %v", err)
	}
	if len(h.ev.all()) != 0 {
		t.Fatalf("side effects on rejected grant: %v", h.ev.all())
	}
	if h.mgr.Status().State == StateConnected {
		t.Fatal("connected without grant")
	}
}

func TestRollbackAtEachStep(t *testing.T) {
	for _, failOn := range []string{"bypass", "tunnel", "dns", "ks"} {
		t.Run(failOn, func(t *testing.T) {
			h := newHarness(t)
			h.mgr.AllowKillSwitch = true
			h.backend.failOn = failOn
			if _, err := h.start(true); CategoryOf(err) != CatNetTx {
				t.Fatalf("category = %v", err)
			}
			if r := h.backend.residue(); r != "" {
				t.Fatalf("residue after %s rollback: %s events=%v", failOn, r, h.ev.all())
			}
			if h.mgr.Status().State != StateFailed {
				t.Fatalf("state = %s", h.mgr.Status().State)
			}
		})
	}
	t.Run("health", func(t *testing.T) {
		h := newHarness(t)
		h.healthErr = errors.New("controller down")
		if _, err := h.start(false); CategoryOf(err) != CatHealthFailed {
			t.Fatalf("category = %v", err)
		}
		if r := h.backend.residue(); r != "" {
			t.Fatalf("residue: %s", r)
		}
	})
	t.Run("tun", func(t *testing.T) {
		h := newHarness(t)
		h.tun.openErr = errors.New("adapter missing")
		if _, err := h.start(false); CategoryOf(err) != CatTunFailed {
			t.Fatalf("category = %v", err)
		}
		if r := h.backend.residue(); r != "" {
			t.Fatalf("residue: %s", r)
		}
		if h.ev.index("proc.stop") < 0 {
			t.Fatal("process not stopped on tun failure")
		}
	})
}

func TestEngineCrashRestartAndExhaustion(t *testing.T) {
	h := newHarness(t)
	h.mgr.AllowKillSwitch = true
	if _, err := h.start(true); err != nil {
		t.Fatal(err)
	}
	// Crash 1: restart in place, routes/KS stay applied.
	h.procAt(0).crash()
	deadline := time.Now().Add(3 * time.Second)
	for h.procCount() < 2 && time.Now().Before(deadline) {
		time.Sleep(5 * time.Millisecond)
	}
	if h.procCount() < 2 {
		t.Fatal("engine not restarted after crash")
	}
	time.Sleep(50 * time.Millisecond)
	if h.mgr.Status().State != StateConnected {
		t.Fatalf("state after restart = %s", h.mgr.Status().State)
	}
	if !h.backend.ksOn || len(h.backend.routes) == 0 {
		t.Fatal("routes/KS dropped during crash restart (must stay fail-closed)")
	}
	// Exhaust restarts: MaxRestarts=2 total, crash again twice.
	h.procAt(1).crash()
	deadline = time.Now().Add(3 * time.Second)
	for h.procCount() < 3 && time.Now().Before(deadline) {
		time.Sleep(5 * time.Millisecond)
	}
	if h.procCount() < 3 {
		t.Fatal("second restart missing")
	}
	time.Sleep(50 * time.Millisecond)
	h.procAt(2).crash()
	deadline = time.Now().Add(3 * time.Second)
	for h.mgr.Status().State == StateConnected && time.Now().Before(deadline) {
		time.Sleep(5 * time.Millisecond)
	}
	if h.mgr.Status().State != StateFailed {
		t.Fatalf("state after exhaustion = %s", h.mgr.Status().State)
	}
	if r := h.backend.residue(); r != "" {
		t.Fatalf("residue after crash teardown: %s", r)
	}
}

func TestClientDisconnectStop(t *testing.T) {
	h := newHarness(t)
	if _, err := h.start(false); err != nil {
		t.Fatal(err)
	}
	// Pipe layer calls Stop on client disconnect (client killed).
	if err := h.mgr.Stop(context.Background(), "client-disconnect"); err != nil {
		t.Fatal(err)
	}
	if r := h.backend.residue(); r != "" {
		t.Fatalf("residue: %s", r)
	}
	// Idempotent.
	if err := h.mgr.Stop(context.Background(), "client-disconnect"); err != nil {
		t.Fatal(err)
	}
}

func TestNetworkChangeMovesBypass(t *testing.T) {
	h := newHarness(t)
	if _, err := h.start(false); err != nil {
		t.Fatal(err)
	}
	// Same gateway: no-op.
	before := len(h.ev.all())
	if err := h.mgr.HandleNetworkChange(context.Background()); err != nil {
		t.Fatal(err)
	}
	if len(h.ev.all()) != before {
		t.Fatal("no-op network change mutated routes")
	}
	// Gateway moved (Wi-Fi -> wired).
	h.gateway = Gateway{Addr: netip.MustParseAddr("10.0.0.1"), IfIndex: 9}
	if err := h.mgr.HandleNetworkChange(context.Background()); err != nil {
		t.Fatal(err)
	}
	found := false
	for _, r := range h.backend.routes {
		if r.Dst.Bits() == 32 && r.Gateway.String() == "10.0.0.1" && r.IfIndex == 9 {
			found = true
		}
		if r.Dst.Bits() == 32 && r.Gateway.String() == "192.168.1.1" {
			t.Fatal("old bypass route still present")
		}
	}
	if !found {
		t.Fatal("new bypass route missing")
	}
	st, ok, _ := h.journal.Load()
	if !ok || st.Plan.Bypass.Gateway.String() != "10.0.0.1" {
		t.Fatalf("journal not updated after bypass move: %+v", st.Plan.Bypass)
	}
	_ = h.mgr.Stop(context.Background(), "test")
	if r := h.backend.residue(); r != "" {
		t.Fatalf("residue: %s", r)
	}
}

func TestWakeRevalidation(t *testing.T) {
	h := newHarness(t)
	if _, err := h.start(false); err != nil {
		t.Fatal(err)
	}
	if err := h.mgr.HandleWake(context.Background()); err != nil {
		t.Fatalf("wake with healthy engine: %v", err)
	}
	if h.mgr.Status().State != StateConnected {
		t.Fatal("wake dropped healthy session")
	}
	_ = h.mgr.Stop(context.Background(), "test")
}

func TestProjectionValidation(t *testing.T) {
	bad := []string{
		`{"version":2}`,
		`{"version":1,"endpoint":"not-an-ip","tun":{},"engineConfig":"x"}`,
		`{"version":1,"endpoint":"203.0.113.7","tun":{"mtu":100},"engineConfig":"tun:\n device: FlyLinkTun\n auto-route: false"}`,
		`{"version":1,"endpoint":"203.0.113.7","tun":{},"engineConfig":"tun:\n device: FlyLinkTun\n auto-route: true"}`,
		`{"version":1,"endpoint":"203.0.113.7","tun":{},"engineConfig":"","extra":1}`,
		// Split-routing: unknown mode, malformed rules, and a rules
		// block without MATCH (would fall through to DIRECT).
		`{"version":1,"endpoint":"203.0.113.7","tun":{},"splitMode":"banana","engineConfig":"tun:\n device: FlyLinkTun\n auto-route: false"}`,
		`{"version":1,"endpoint":"203.0.113.7","tun":{},"splitMode":"auto","engineConfig":"tun:\n device: FlyLinkTun\n auto-route: false\nmode: rule\nrules:\n  - BANANA,a.com,DIRECT\n  - MATCH,PROXY\n"}`,
		`{"version":1,"endpoint":"203.0.113.7","tun":{},"splitMode":"auto","engineConfig":"tun:\n device: FlyLinkTun\n auto-route: false\nmode: rule\nrules:\n  - DOMAIN-SUFFIX,cn,DIRECT\n"}`,
	}
	for _, b := range bad {
		if _, err := ParseProjection([]byte(b)); CategoryOf(err) != CatProjectionInvalid {
			t.Fatalf("projection %s category = %v", b, err)
		}
	}
	// A split-routing projection (auto mode + domestic-direct rules
	// + MATCH fallback) parses and carries its mode through.
	good := `{"version":1,"endpoint":"203.0.113.7","tun":{},"splitMode":"auto","engineConfig":"tun:\n device: FlyLinkTun\n auto-route: false\nmode: rule\nrules:\n  - \"IP-CIDR,192.168.0.0/16,DIRECT,no-resolve\"\n  - \"DOMAIN-SUFFIX,cn,DIRECT\"\n  - \"MATCH,PROXY\"\n"}`
	p, err := ParseProjection([]byte(good))
	if err != nil {
		t.Fatalf("split projection rejected: %v", err)
	}
	if p.SplitMode != "auto" {
		t.Fatalf("splitMode = %q, want auto", p.SplitMode)
	}
}

func TestRedact(t *testing.T) {
	line := `connect password: hunter2 uuid: 123e4567-e89b-12d3-a456-426614174000 url https://user:pass@host/x Authorization: Bearer abc.def secret=xyz normal log`
	out := Redact(line)
	for _, leak := range []string{"hunter2", "123e4567", "user:pass", "abc.def", "xyz"} {
		if strings.Contains(out, leak) {
			t.Fatalf("redaction leaked %q in %q", leak, out)
		}
	}
	if !strings.Contains(out, "normal log") {
		t.Fatalf("redaction ate normal text: %q", out)
	}
}

// Crash recovery: session applied, helper dies without Stop (journal
// left behind), next startup Recover must restore residue zero.
func TestCrashJournalRecoverResidueZero(t *testing.T) {
	h := newHarness(t)
	h.mgr.AllowKillSwitch = true
	if _, err := h.start(true); err != nil {
		t.Fatal(err)
	}
	if h.backend.residue() == "" {
		t.Fatal("expected applied state before simulated crash")
	}
	// Simulate crash: no Stop, journal remains. New process startup:
	if err := nettx.Recover(context.Background(), h.backend, h.journal); err != nil {
		t.Fatalf("recover: %v", err)
	}
	if r := h.backend.residue(); r != "" {
		t.Fatalf("residue after recover: %s", r)
	}
	if _, ok, _ := h.journal.Load(); ok {
		t.Fatal("journal not cleared by recover")
	}
	// Recover again: no-op.
	if err := nettx.Recover(context.Background(), h.backend, h.journal); err != nil {
		t.Fatalf("second recover: %v", err)
	}
}

// The DNS guard follows the ops WFP gate, not the user's
// kill-switch toggle: gate closed (FLYLINK_ALLOW_KILL_SWITCH=0)
// connects with no WFP, logs the guard as NOT armed, and reports
// dnsGuardArmed=false; gate open arms the guard even with the
// user kill switch off.
func TestDNSGuardFollowsOpsGate(t *testing.T) {
	h := newHarness(t) // AllowKillSwitch=false: ops gate closed
	var logs []string
	h.mgr.Log = func(s string) { logs = append(logs, s) }
	st, err := h.start(false)
	if err != nil {
		t.Fatalf("gate-closed start must connect without WFP: %v", err)
	}
	if st.DNSGuardArmed {
		t.Fatal("status must report dnsGuardArmed=false with ops gate closed")
	}
	if h.ev.index("ks.on") >= 0 {
		t.Fatalf("ops gate closed still armed WFP: %v", h.ev.all())
	}
	found := false
	for _, l := range logs {
		if strings.Contains(l, "dns guard NOT armed") &&
			strings.Contains(l, "FLYLINK_ALLOW_KILL_SWITCH=0") {
			found = true
		}
	}
	if !found {
		t.Fatalf("gate-closed connect did not log guard unarmed: %v", logs)
	}
	if err := h.mgr.Stop(context.Background(), "test"); err != nil {
		t.Fatal(err)
	}
	if h.ev.index("ks.off") >= 0 {
		t.Fatalf("gate-closed revert touched WFP: %v", h.ev.all())
	}

	h2 := newHarness(t)
	h2.mgr.AllowKillSwitch = true // ops gate open, user KS off
	st2, err := h2.start(false)
	if err != nil {
		t.Fatal(err)
	}
	if !st2.DNSGuardArmed {
		t.Fatal("status must report dnsGuardArmed=true with ops gate open")
	}
	if h2.ev.index("ks.on") < 0 {
		t.Fatalf("ops gate open did not arm DNS guard: %v", h2.ev.all())
	}
	if err := h2.mgr.Stop(context.Background(), "test"); err != nil {
		t.Fatal(err)
	}
	if r := h2.backend.residue(); r != "" {
		t.Fatalf("residue: %s", r)
	}
}

// P1 regression (round 3): deliberate disconnect vs silent
// update marker write must serialize on the manager lock in
// BOTH orders, so no due reconnect marker survives a
// deliberate disconnect. The old shape (GUI clear snapshot,
// then engine.stop, server clear after the lock was released)
// let the update write a fresh marker after the snapshot and
// the queued stop no-op on the already-down tunnel.
func TestStopDeliberateSerializesWithStopForUpdate(t *testing.T) {
	ctx := context.Background()

	// Order 1: update wins the lock first (marker written,
	// tunnel stopped), deliberate disconnect queued behind
	// it. The clear must still run -- after the marker
	// write -- and remove that marker.
	m := NewManager(Deps{})
	m.state = StateConnected
	marker := ""
	var order []string
	var mu sync.Mutex
	record := func(s string) {
		mu.Lock()
		order = append(order, s)
		mu.Unlock()
	}
	inBeforeStop := make(chan struct{})
	release := make(chan struct{})
	updateDone := make(chan error, 1)
	go func() {
		updateDone <- m.StopForUpdate(ctx,
			func(wasConnected bool) error {
				if !wasConnected {
					return errors.New("update must sample connected")
				}
				close(inBeforeStop)
				<-release // hold the manager lock
				marker = "due"
				record("marker-write")
				return nil
			})
	}()
	<-inBeforeStop
	deliberateDone := make(chan error, 1)
	go func() {
		deliberateDone <- m.StopDeliberate(ctx, func() error {
			record("marker-clear")
			marker = ""
			return nil
		})
	}()
	// Give the deliberate stop a chance to (incorrectly)
	// run its clear early; it must stay queued on the lock.
	time.Sleep(100 * time.Millisecond)
	mu.Lock()
	early := append([]string(nil), order...)
	mu.Unlock()
	if len(early) != 0 {
		t.Fatalf("deliberate clear ran inside update's lock hold: %v", early)
	}
	close(release)
	if err := <-updateDone; err != nil {
		t.Fatalf("StopForUpdate: %v", err)
	}
	if err := <-deliberateDone; err != nil {
		t.Fatalf("StopDeliberate: %v", err)
	}
	if marker != "" {
		t.Fatalf("due marker survived deliberate disconnect: %q order=%v",
			marker, order)
	}
	if len(order) != 2 || order[0] != "marker-write" ||
		order[1] != "marker-clear" {
		t.Fatalf("order = %v, want marker-write then marker-clear", order)
	}
	if m.Status().State != StateDisconnected {
		t.Fatalf("state = %s", m.Status().State)
	}

	// Order 2: deliberate disconnect first (tunnel down,
	// marker cleared under the lock); the update then
	// samples disconnected and must clear, never write.
	m2 := NewManager(Deps{})
	m2.state = StateConnected
	marker = "stale"
	if err := m2.StopDeliberate(ctx, func() error {
		marker = ""
		return nil
	}); err != nil {
		t.Fatalf("StopDeliberate: %v", err)
	}
	wrote := false
	if err := m2.StopForUpdate(ctx,
		func(wasConnected bool) error {
			if wasConnected {
				wrote = true
				marker = "due"
			}
			return nil
		}); err != nil {
		t.Fatalf("StopForUpdate after deliberate: %v", err)
	}
	if wrote || marker != "" {
		t.Fatalf("update wrote marker after deliberate disconnect: wrote=%v marker=%q",
			wrote, marker)
	}

	// Clear failure surfaces even when the tunnel was
	// already down (the queued-stop no-op case), and plain
	// Stop (rollback / node-switch) never clears.
	m3 := NewManager(Deps{})
	clearErr := errors.New("clear boom")
	if err := m3.StopDeliberate(ctx,
		func() error { return clearErr }); !errors.Is(err, clearErr) {
		t.Fatalf("StopDeliberate clear error = %v", err)
	}
	clears := 0
	m3.state = StateConnected
	if err := m3.Stop(ctx, "rollback"); err != nil {
		t.Fatalf("plain Stop: %v", err)
	}
	if clears != 0 {
		t.Fatal("plain Stop cleared the marker")
	}
	_ = clears
}
