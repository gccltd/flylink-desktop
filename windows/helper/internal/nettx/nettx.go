// Package nettx is the platform-neutral core of the Windows network
// transaction: the ordered, rollback-capable application of bypass and
// tunnel routes, DNS servers, and the kill switch.
//
// It deliberately does not mutate the operating system itself. A Backend
// performs the real OS operations (on Windows: IP Helper API for routes
// and DNS, WFP for the kill switch); that backend is wired and verified
// separately in an isolated real-machine run. The engine session
// (internal/engine) drives Apply/Revert only after a verified Grant;
// the kill switch additionally stays gated off until its isolated
// real-machine verification passes.
//
// Safety invariants enforced here, before any backend call:
//
//   - If tunnel routes cover the default route, a host route pinning the
//     server endpoint to the original gateway/interface is mandatory.
//     Without it the tunnel would route its own endpoint traffic into
//     itself and black-hole.
//   - The kill switch, when enabled, must allow the endpoint, or it
//     would cut the tunnel it protects.
//   - Steps apply in a fixed order (bypass route, tunnel routes, DNS,
//     kill switch last) and roll back in exact reverse order on any
//     failure. A journal of applied steps is persisted before each step
//     so a crashed helper can revert on next start (Recover).
package nettx

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/netip"
	"os"
	"path/filepath"
)

// Route is one routing-table entry the transaction installs.
type Route struct {
	Dst     netip.Prefix `json:"dst"`
	Gateway netip.Addr   `json:"gateway"`
	IfIndex int          `json:"ifIndex"`
	Metric  int          `json:"metric"`
}

func (r Route) String() string {
	return fmt.Sprintf("%s via %s if %d metric %d", r.Dst, r.Gateway, r.IfIndex, r.Metric)
}

// KillSwitch describes the fail-closed firewall state applied last.
// The rule plan derived from it (BuildKillSwitchRules) permits only
// the endpoint host route, the TUN interface, loopback, DHCP/NDP
// infrastructure and optionally the LAN, blocks DNS outside the
// tunnel, and blocks everything else in both families.
type KillSwitch struct {
	Enabled bool `json:"enabled"`
	// AllowEndpoint must equal Plan.Endpoint when Enabled.
	AllowEndpoint netip.Addr `json:"allowEndpoint"`
	// AllowLAN keeps RFC1918 / link-local / ULA / LAN discovery
	// traffic outside the block (DNS to the LAN is still blocked).
	AllowLAN bool `json:"allowLan"`
	// TunIfIndex is the TUN interface index whose traffic is
	// permitted. Required (> 0) to enable: without it the switch
	// would block the tunnel's own data plane, so
	// BuildKillSwitchRules refuses and Apply rolls back. It is not
	// required by Plan.Validate so a journal written by an older
	// build (which never enabled the switch) can still be recovered.
	TunIfIndex int `json:"tunIfIndex,omitempty"`
	// DNSGuard arms only the DNS leak guard (BuildDNSGuardRules:
	// block DNS outside the tunnel, permit TUN/loopback/fixed
	// resolvers) without the kill switch's block-all. It is
	// independent of Enabled (the user's kill-switch toggle): the
	// caller arms it for every connection unless the ops WFP gate
	// (FLYLINK_ALLOW_KILL_SWITCH=0) is closed — that emergency
	// switch disables ALL WFP, guard included, and the caller must
	// say so in log/status rather than connect silently unguarded.
	// It is split-routing correctness (the LAN gateway resolver
	// must not win Windows' parallel resolution race), not drop
	// protection. Absent in journals from older builds, which
	// recover as before.
	DNSGuard bool `json:"dnsGuard,omitempty"`
}

// Armed reports whether any WFP plan (kill switch or DNS guard)
// must be installed for this plan.
func (ks KillSwitch) Armed() bool { return ks.Enabled || ks.DNSGuard }

// Plan is a complete, self-describing network transaction. It is JSON
// serialisable so the journal can persist it verbatim for recovery.
type Plan struct {
	// Endpoint is the tunnel server address (already resolved; DNS
	// resolution must happen before the transaction, never inside it).
	Endpoint netip.Addr `json:"endpoint"`
	// Bypass is the host route pinning Endpoint to the original
	// gateway/interface. Required when TunnelRoutes cover default.
	Bypass *Route `json:"bypass,omitempty"`
	// TunnelRoutes are installed via the TUN interface, typically the
	// split defaults 0.0.0.0/1 + 128.0.0.0/1 (and ::/1 + 8000::/1).
	TunnelRoutes []Route `json:"tunnelRoutes"`
	// DNSIfIndex/DNSServers: servers set on the TUN interface.
	// Empty DNSServers leaves DNS untouched.
	DNSIfIndex int          `json:"dnsIfIndex,omitempty"`
	DNSServers []netip.Addr `json:"dnsServers,omitempty"`
	KillSwitch KillSwitch   `json:"killSwitch"`
}

// coversDefault reports whether the tunnel routes capture the default
// route for the endpoint's address family (split defaults included).
func (p Plan) coversDefault() bool {
	for _, r := range p.TunnelRoutes {
		if r.Dst.Bits() <= 1 && r.Dst.Addr().Is4() == p.Endpoint.Is4() {
			return true
		}
	}
	return false
}

// Validate checks the plan's safety invariants. It performs no I/O.
func (p Plan) Validate() error {
	if !p.Endpoint.IsValid() || p.Endpoint.IsUnspecified() {
		return errors.New("nettx: endpoint must be a valid, specified address")
	}
	if len(p.TunnelRoutes) == 0 {
		return errors.New("nettx: at least one tunnel route is required")
	}
	seen := map[string]bool{}
	for _, r := range p.TunnelRoutes {
		if err := validateRoute(r); err != nil {
			return err
		}
		if seen[r.Dst.String()] {
			return fmt.Errorf("nettx: duplicate tunnel route %s", r.Dst)
		}
		seen[r.Dst.String()] = true
	}
	if p.coversDefault() {
		if p.Bypass == nil {
			return errors.New("nettx: tunnel routes cover the default route but no endpoint bypass route is set")
		}
		if err := validateRoute(*p.Bypass); err != nil {
			return err
		}
		hostBits := 32
		if p.Endpoint.Is6() {
			hostBits = 128
		}
		if p.Bypass.Dst.Addr() != p.Endpoint || p.Bypass.Dst.Bits() != hostBits {
			return fmt.Errorf("nettx: bypass route must be the endpoint host route %s/%d, got %s",
				p.Endpoint, hostBits, p.Bypass.Dst)
		}
		for _, r := range p.TunnelRoutes {
			if r.IfIndex == p.Bypass.IfIndex {
				return errors.New("nettx: bypass route must not use the tunnel interface")
			}
		}
	}
	for _, s := range p.DNSServers {
		if !s.IsValid() || s.IsUnspecified() || s.IsLoopback() {
			return fmt.Errorf("nettx: invalid DNS server %s", s)
		}
	}
	if len(p.DNSServers) > 0 && p.DNSIfIndex <= 0 {
		return errors.New("nettx: DNS servers set but DNS interface index is not positive")
	}
	if p.KillSwitch.Enabled && p.KillSwitch.AllowEndpoint != p.Endpoint {
		return errors.New("nettx: kill switch must allow the tunnel endpoint")
	}
	if p.KillSwitch.TunIfIndex < 0 {
		return errors.New("nettx: kill switch TUN interface index is negative")
	}
	// DNSGuard without TunIfIndex is not a Validate error: a
	// journaled plan must stay recoverable, and enabling fails
	// closed at rule construction (BuildDNSGuardRules) instead.
	return nil
}

func validateRoute(r Route) error {
	if !r.Dst.IsValid() || r.Dst != r.Dst.Masked() {
		return fmt.Errorf("nettx: route destination %s is not a masked prefix", r.Dst)
	}
	if !r.Gateway.IsValid() || r.Gateway.IsUnspecified() {
		return fmt.Errorf("nettx: route %s has no valid gateway", r.Dst)
	}
	if r.Dst.Addr().Is4() != r.Gateway.Is4() {
		return fmt.Errorf("nettx: route %s gateway family mismatch", r.Dst)
	}
	if r.IfIndex <= 0 {
		return fmt.Errorf("nettx: route %s interface index is not positive", r.Dst)
	}
	if r.Metric < 0 {
		return fmt.Errorf("nettx: route %s metric is negative", r.Dst)
	}
	return nil
}

// BuildPlan constructs the standard full-tunnel plan: endpoint bypass
// host route via the original gateway, split-default tunnel routes via
// the TUN interface, DNS on the TUN interface, kill switch allowing the
// endpoint. Split defaults are added per family only when that family's TUN
// gateway is given, which the caller must base on the TUN interface
// actually carrying the family.
// tunGateway4/tunGateway6 are the TUN interface addresses per family;
// pass an invalid Addr for a family the TUN does not carry, and no
// routes for that family are produced.
// killSwitch is the user's drop-protection toggle (already gated by
// the caller); dnsGuard is the DNS leak guard, armed for every
// connection while the ops WFP gate is open and false only when that
// gate (FLYLINK_ALLOW_KILL_SWITCH=0) disables WFP entirely. With
// both false the plan installs no WFP at all — on Windows non-amd64,
// where the WFP backend is unsupported, that is the only way to
// connect (explicitly unguarded); with dnsGuard true such a build
// fails closed at the kill-switch step and rolls back.
func BuildPlan(endpoint, origGateway netip.Addr, origIfIndex int,
	tunGateway4, tunGateway6 netip.Addr, tunIfIndex int,
	dnsServers []netip.Addr, killSwitch, dnsGuard bool) Plan {
	hostBits := 32
	if endpoint.Is6() {
		hostBits = 128
	}
	var routes []Route
	if tunGateway4.IsValid() {
		routes = append(routes,
			Route{Dst: netip.MustParsePrefix("0.0.0.0/1"), Gateway: tunGateway4, IfIndex: tunIfIndex, Metric: 5},
			Route{Dst: netip.MustParsePrefix("128.0.0.0/1"), Gateway: tunGateway4, IfIndex: tunIfIndex, Metric: 5})
	}
	if tunGateway6.IsValid() {
		routes = append(routes,
			Route{Dst: netip.MustParsePrefix("::/1"), Gateway: tunGateway6, IfIndex: tunIfIndex, Metric: 5},
			Route{Dst: netip.MustParsePrefix("8000::/1"), Gateway: tunGateway6, IfIndex: tunIfIndex, Metric: 5})
	}
	return Plan{
		Endpoint: endpoint,
		Bypass: &Route{
			Dst:     netip.PrefixFrom(endpoint, hostBits),
			Gateway: origGateway, IfIndex: origIfIndex, Metric: 5,
		},
		TunnelRoutes: routes,
		DNSIfIndex:   tunIfIndex,
		DNSServers:   dnsServers,
		KillSwitch: KillSwitch{Enabled: killSwitch, AllowEndpoint: endpoint,
			AllowLAN: true, TunIfIndex: tunIfIndex, DNSGuard: dnsGuard},
	}
}

// Backend performs the real OS mutations. Implementations must make
// each call safe to retry: adding an existing identical route, deleting
// an absent route, and disabling an already-disabled kill switch are
// successes, because rollback and crash recovery replay steps whose
// original outcome may be unknown.
type Backend interface {
	AddRoute(ctx context.Context, r Route) error
	DeleteRoute(ctx context.Context, r Route) error
	// SetDNS sets servers on the interface and returns the previous
	// servers so the transaction can restore them exactly. Once the
	// previous value has been read it MUST be returned even when a
	// later step (set, readback verify) fails: the interface may
	// already carry the new servers, and rollback needs the exact
	// original (a nil previous means DHCP automatic / unknown and
	// restores as DHCP). apply
	// distinguishes the connect path (must succeed and read back
	// verified — a silently unset TUN DNS leaks system resolution
	// to the LAN gateway) from revert/recovery (a vanished adapter
	// is already clean and must not strand the journal).
	SetDNS(ctx context.Context, ifIndex int, servers []netip.Addr, apply bool) (previous []netip.Addr, err error)
	EnableKillSwitch(ctx context.Context, ks KillSwitch) error
	DisableKillSwitch(ctx context.Context) error
}

// Step names recorded in the journal, in apply order.
const (
	StepBypass     = "bypass-route"
	StepTunnel     = "tunnel-routes"
	StepDNS        = "dns"
	StepKillSwitch = "kill-switch"
)

// Journal persists transaction state for crash recovery.
type Journal interface {
	Save(state State) error
	Load() (State, bool, error)
	Clear() error
}

// State is the journaled transaction: the plan, the steps known to be
// applied, and the DNS servers to restore.
type State struct {
	Plan        Plan         `json:"plan"`
	Applied     []string     `json:"applied"`
	PreviousDNS []netip.Addr `json:"previousDns,omitempty"`
}

// Tx is one network transaction against a Backend.
type Tx struct {
	backend Backend
	journal Journal // may be nil (tests); production must set it
	plan    Plan
	state   State
}

// New validates the plan and returns a transaction ready to Apply.
func New(backend Backend, journal Journal, plan Plan) (*Tx, error) {
	if backend == nil {
		return nil, errors.New("nettx: backend is nil")
	}
	if err := plan.Validate(); err != nil {
		return nil, err
	}
	return &Tx{backend: backend, journal: journal, plan: plan,
		state: State{Plan: plan}}, nil
}

func (t *Tx) save() error {
	if t.journal == nil {
		return nil
	}
	return t.journal.Save(t.state)
}

func (t *Tx) applied(step string) bool {
	for _, s := range t.state.Applied {
		if s == step {
			return true
		}
	}
	return false
}

// Apply installs the plan in fixed order. The journal is written before
// each step (recording intent plus everything already applied), so a
// crash mid-step still leaves enough state for Recover to revert; the
// Backend's retry-safety covers the step whose outcome was lost.
// On any failure, already-applied steps roll back in reverse order and
// the returned error joins the cause with any rollback failures.
func (t *Tx) Apply(ctx context.Context) error {
	steps := []struct {
		name string
		run  func(context.Context) error
	}{
		{StepBypass, func(ctx context.Context) error {
			if t.plan.Bypass == nil {
				return nil
			}
			return t.backend.AddRoute(ctx, *t.plan.Bypass)
		}},
		{StepTunnel, func(ctx context.Context) error {
			for _, r := range t.plan.TunnelRoutes {
				if err := t.backend.AddRoute(ctx, r); err != nil {
					return err
				}
			}
			return nil
		}},
		{StepDNS, func(ctx context.Context) error {
			if len(t.plan.DNSServers) == 0 {
				return nil
			}
			prev, err := t.backend.SetDNS(ctx, t.plan.DNSIfIndex, t.plan.DNSServers, true)
			if prev != nil {
				// Save even on failure (readback mismatch after a
				// successful set): rollback/recover must restore
				// the exact original, not DHCP. A nil prev is
				// DHCP/unknown and already restores as DHCP.
				t.state.PreviousDNS = prev
			}
			return err
		}},
		{StepKillSwitch, func(ctx context.Context) error {
			if !t.plan.KillSwitch.Armed() {
				return nil
			}
			return t.backend.EnableKillSwitch(ctx, t.plan.KillSwitch)
		}},
	}
	for _, step := range steps {
		if t.applied(step.name) {
			continue
		}
		// Journal intent: record the step before running it. If we die
		// during the step, Recover reverts it too, which is safe because
		// every backend revert is retry-safe.
		t.state.Applied = append(t.state.Applied, step.name)
		if err := t.save(); err != nil {
			t.state.Applied = t.state.Applied[:len(t.state.Applied)-1]
			return t.rollback(ctx, fmt.Errorf("nettx: journal before %s: %w", step.name, err))
		}
		if err := step.run(ctx); err != nil {
			// Persist anything the failed step learned (the DNS
			// step's PreviousDNS) before rolling back, so if the
			// rollback itself fails — or the process dies during
			// it — the journal Recover replays still restores the
			// exact original instead of DHCP.
			if serr := t.save(); serr != nil {
				err = errors.Join(err,
					fmt.Errorf("nettx: journal after failed %s: %w", step.name, serr))
			}
			return t.rollback(ctx, fmt.Errorf("nettx: apply %s: %w", step.name, err))
		}
		if err := t.save(); err != nil {
			return t.rollback(ctx, fmt.Errorf("nettx: journal after %s: %w", step.name, err))
		}
	}
	return nil
}

// rollback reverts applied steps (including a possibly half-applied
// current step) in reverse order and clears the journal on success.
func (t *Tx) rollback(ctx context.Context, cause error) error {
	if err := t.revert(ctx); err != nil {
		return errors.Join(cause, err)
	}
	return cause
}

// State returns the journaled transaction state (plan, applied steps,
// previous DNS). The engine session uses it to re-journal after moving
// the bypass route on a network change, so Recover still describes the
// real routing table.
func (t *Tx) State() State {
	st := t.state
	st.Applied = append([]string(nil), t.state.Applied...)
	st.PreviousDNS = append([]netip.Addr(nil), t.state.PreviousDNS...)
	return st
}

// ReplacePlan swaps the transaction plan after the caller has already
// mutated the OS to match it (network-change bypass move: new route
// added, old deleted). Applied steps and previous DNS carry over, and
// the journal is rewritten so Recover/Revert delete exactly what is
// installed now — without this, teardown would delete the old bypass
// and strand the new one.
func (t *Tx) ReplacePlan(plan Plan) error {
	if err := plan.Validate(); err != nil {
		return err
	}
	t.plan = plan
	t.state.Plan = plan
	return t.save()
}

// Revert tears the transaction down in reverse apply order. It is safe
// to call repeatedly and after a partial Apply. The journal is cleared
// only when every step reverted; otherwise it stays for Recover.
func (t *Tx) Revert(ctx context.Context) error { return t.revert(ctx) }

func (t *Tx) revert(ctx context.Context) error {
	var errs []error
	// Reverse order: kill switch first (so teardown traffic is not
	// blocked), then DNS, tunnel routes, bypass route last.
	if t.applied(StepKillSwitch) && t.plan.KillSwitch.Armed() {
		if err := t.backend.DisableKillSwitch(ctx); err != nil {
			errs = append(errs, fmt.Errorf("nettx: disable kill switch: %w", err))
		}
	}
	if t.applied(StepDNS) && len(t.plan.DNSServers) > 0 {
		if _, err := t.backend.SetDNS(ctx, t.plan.DNSIfIndex, t.state.PreviousDNS, false); err != nil {
			errs = append(errs, fmt.Errorf("nettx: restore DNS: %w", err))
		}
	}
	if t.applied(StepTunnel) {
		for i := len(t.plan.TunnelRoutes) - 1; i >= 0; i-- {
			if err := t.backend.DeleteRoute(ctx, t.plan.TunnelRoutes[i]); err != nil {
				errs = append(errs, fmt.Errorf("nettx: delete tunnel route %s: %w",
					t.plan.TunnelRoutes[i].Dst, err))
			}
		}
	}
	if t.applied(StepBypass) && t.plan.Bypass != nil {
		if err := t.backend.DeleteRoute(ctx, *t.plan.Bypass); err != nil {
			errs = append(errs, fmt.Errorf("nettx: delete bypass route: %w", err))
		}
	}
	if len(errs) > 0 {
		return errors.Join(errs...)
	}
	t.state.Applied = nil
	if t.journal != nil {
		if err := t.journal.Clear(); err != nil {
			return fmt.Errorf("nettx: clear journal: %w", err)
		}
	}
	return nil
}

// Recover reverts a journaled transaction left behind by a crashed or
// killed helper. It is a no-op when no journal state exists. The helper
// must call it at startup, before accepting engine.start, so a crash
// never leaves routes, DNS, or a kill switch stranded.
func Recover(ctx context.Context, backend Backend, journal Journal) error {
	if backend == nil || journal == nil {
		return errors.New("nettx: recover requires backend and journal")
	}
	state, ok, err := journal.Load()
	if err != nil {
		return fmt.Errorf("nettx: load journal: %w", err)
	}
	if !ok || len(state.Applied) == 0 {
		return nil
	}
	if err := state.Plan.Validate(); err != nil {
		return fmt.Errorf("nettx: journaled plan is invalid, refusing to guess: %w", err)
	}
	tx := &Tx{backend: backend, journal: journal, plan: state.Plan, state: state}
	return tx.revert(ctx)
}

// FileJournal is a Journal backed by one JSON file, written atomically
// (temp file + rename, 0600) so a crash cannot leave a torn state.
type FileJournal struct{ Path string }

func (j FileJournal) Save(state State) error {
	data, err := json.Marshal(state)
	if err != nil {
		return err
	}
	dir := filepath.Dir(j.Path)
	tmp, err := os.CreateTemp(dir, ".nettx-journal-*")
	if err != nil {
		return err
	}
	tmpName := tmp.Name()
	defer os.Remove(tmpName)
	if err := tmp.Chmod(0o600); err != nil {
		tmp.Close()
		return err
	}
	if _, err := tmp.Write(data); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Sync(); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Close(); err != nil {
		return err
	}
	return os.Rename(tmpName, j.Path)
}

func (j FileJournal) Load() (State, bool, error) {
	data, err := os.ReadFile(j.Path)
	if errors.Is(err, os.ErrNotExist) {
		return State{}, false, nil
	}
	if err != nil {
		return State{}, false, err
	}
	var state State
	if err := json.Unmarshal(data, &state); err != nil {
		return State{}, false, fmt.Errorf("nettx: corrupt journal %s: %w", j.Path, err)
	}
	return state, true, nil
}

func (j FileJournal) Clear() error {
	err := os.Remove(j.Path)
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	return err
}
