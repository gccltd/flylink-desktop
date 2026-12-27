// Package engine is the helper's real tunnel session (M3+M4 skeleton):
// it consumes a verified Connection Grant plus the staged config
// projection, supervises the Mihomo subprocess, brings up the TUN
// interface, applies the nettx route/DNS/kill-switch transaction
// (kill switch last on, first off), and tears everything down in exact
// reverse order. CONNECTED is reported only after every step succeeded;
// any failure rolls back to the pre-connection state and reports a
// category. Nothing here simulates a connection.
//
// Mihomo is an external GPL-3.0 binary: it is never committed to this
// repository, is located only via explicit helper configuration, may be
// pinned by SHA-256, and must not be distributed until the licence
// review passes (internal testing only until then).
package engine

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/netip"
	"strings"
	"sync"
	"time"

	"flylink/windows-helper/internal/grant"
	"flylink/windows-helper/internal/nettx"
	"flylink/windows-helper/internal/routing"
)

// Session states reported to the client. Only CONNECTED means traffic
// is actually routed into the tunnel.
const (
	StateDisconnected  = "DISCONNECTED"
	StateConnecting    = "CONNECTING"
	StateConnected     = "CONNECTED"
	StateDisconnecting = "DISCONNECTING"
	StateFailed        = "FAILED"
)

// Failure categories (IPC error codes).
const (
	CatAlreadyConnected  = "ENGINE_ALREADY_CONNECTED"
	CatProjectionInvalid = "CONFIG_PROJECTION_INVALID"
	CatBinaryMissing     = "ENGINE_BINARY_MISSING"
	CatBinaryHash        = "ENGINE_BINARY_HASH_MISMATCH"
	CatStartFailed       = "ENGINE_START_FAILED"
	CatHealthFailed      = "ENGINE_HEALTH_FAILED"
	CatTunFailed         = "TUN_FAILED"
	CatTunMode           = "TUN_MODE_UNSUPPORTED"
	CatGateway           = "GATEWAY_DISCOVERY_FAILED"
	CatOtherTun          = "OTHER_TUN_ACTIVE"
	CatNetTx             = "NETTX_FAILED"
	CatKillSwitchGate    = "KILL_SWITCH_NOT_ENABLED"
	CatRecoveryRequired  = "RECOVERY_REQUIRED"
	CatNotConfigured     = grant.CatNotConfigured
)

// Error carries a category for the IPC layer.
type Error struct {
	Category string
	Detail   string
}

func (e *Error) Error() string {
	if e.Detail == "" {
		return e.Category
	}
	return e.Category + ": " + e.Detail
}

func failf(cat, format string, args ...any) *Error {
	return &Error{Category: cat, Detail: fmt.Sprintf(format, args...)}
}

// CategoryOf extracts a category from grant/engine errors.
func CategoryOf(err error) string {
	if c := grant.CategoryOf(err); c != "" {
		return c
	}
	var ee *Error
	if errors.As(err, &ee) {
		return ee.Category
	}
	return ""
}

// TunConfig describes the tunnel interface. Mode "engine" (default):
// Mihomo's TUN inbound creates the Wintun adapter and the helper waits
// for it, then owns routes/DNS/kill switch. Mode "helper": the helper
// creates the Wintun adapter+session itself and pumps packets to a
// PacketSink; stock Mihomo has no external packet-fd interface, so this
// mode refuses to start unless a sink is wired (never faked).
type TunConfig struct {
	Name     string `json:"name"`
	Mode     string `json:"mode,omitempty"`
	Address4 string `json:"address4,omitempty"` // CIDR, e.g. 172.19.0.1/30
	Address6 string `json:"address6,omitempty"`
	MTU      int    `json:"mtu,omitempty"`
}

// Projection is the minimal per-connection config delivered with the
// Grant (D2). It exists only in memory: the staged bytes are wiped
// after start/stop, EngineConfig is handed to Mihomo over stdin, and
// crash residue in the state directory is cleaned at startup. The
// config_hash in the Grant covers the exact staged bytes of this JSON.
type Projection struct {
	Version    int       `json:"version"`
	Endpoint   string    `json:"endpoint"` // IP literal, resolved before the transaction
	DNS        []string  `json:"dns,omitempty"`
	Tun        TunConfig `json:"tun"`
	KillSwitch bool      `json:"killSwitch,omitempty"`
	AllowLAN   bool      `json:"allowLan,omitempty"`
	// SplitMode is the split-routing mode the backend projected
	// into EngineConfig's rules (global/rule/auto; empty on
	// pre-split-routing projections). It is observability only:
	// the rules block itself is what Mihomo enforces, and it is
	// validated below either way. See docs/SPLIT-ROUTING.md.
	SplitMode    string `json:"splitMode,omitempty"`
	EngineConfig string `json:"engineConfig"` // Mihomo YAML, memory only
}

const (
	DefaultTunName = "FlyLinkTun"
	DefaultMTU     = 1400
	MinMTU         = 576
	MaxMTU         = 9000
)

// ParseProjection strictly parses and validates the staged config.
// It runs before Grant consumption so a malformed projection does not
// burn the one-time Challenge.
func ParseProjection(staged []byte) (Projection, error) {
	var p Projection
	dec := json.NewDecoder(strings.NewReader(string(staged)))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&p); err != nil {
		return p, failf(CatProjectionInvalid, "json: %v", err)
	}
	if p.Version != 1 {
		return p, failf(CatProjectionInvalid, "version %d", p.Version)
	}
	ep, err := netip.ParseAddr(p.Endpoint)
	if err != nil || ep.IsUnspecified() || ep.IsLoopback() {
		return p, failf(CatProjectionInvalid, "endpoint must be a routable IP literal")
	}
	for _, d := range p.DNS {
		a, err := netip.ParseAddr(d)
		if err != nil || a.IsUnspecified() || a.IsLoopback() {
			return p, failf(CatProjectionInvalid, "dns server %q", d)
		}
	}
	if p.Tun.Name == "" {
		p.Tun.Name = DefaultTunName
	}
	if p.Tun.Mode == "" {
		p.Tun.Mode = "engine"
	}
	if p.Tun.Mode != "engine" && p.Tun.Mode != "helper" {
		return p, failf(CatProjectionInvalid, "tun.mode %q", p.Tun.Mode)
	}
	if p.Tun.MTU == 0 {
		p.Tun.MTU = DefaultMTU
	}
	if p.Tun.MTU < MinMTU || p.Tun.MTU > MaxMTU {
		return p, failf(CatProjectionInvalid, "tun.mtu %d outside %d-%d", p.Tun.MTU, MinMTU, MaxMTU)
	}
	if p.Tun.Address4 != "" {
		if _, err := netip.ParsePrefix(p.Tun.Address4); err != nil {
			return p, failf(CatProjectionInvalid, "tun.address4: %v", err)
		}
	}
	if p.Tun.Address6 != "" {
		if _, err := netip.ParsePrefix(p.Tun.Address6); err != nil {
			return p, failf(CatProjectionInvalid, "tun.address6: %v", err)
		}
	}
	if strings.TrimSpace(p.EngineConfig) == "" {
		return p, failf(CatProjectionInvalid, "engineConfig empty")
	}
	if !routing.ValidSplitMode(p.SplitMode) {
		return p, failf(CatProjectionInvalid, "splitMode %q", p.SplitMode)
	}
	// Split-routing rules are validated here, before the Grant is
	// consumed: a malformed rules block must fail categorized, not
	// as an opaque Mihomo start error after the Challenge burned.
	if err := routing.ValidateEngineRules(p.EngineConfig); err != nil {
		return p, failf(CatProjectionInvalid, "engineConfig %v", err)
	}
	if p.Tun.Mode == "engine" {
		// The helper owns routes/DNS/kill switch; Mihomo must not also
		// auto-route or the transaction journal would not describe the
		// real routing table and recovery could strand routes.
		if !strings.Contains(p.EngineConfig, "auto-route: false") &&
			!strings.Contains(p.EngineConfig, "auto-route:false") {
			return p, failf(CatProjectionInvalid, "engineConfig tun must set auto-route: false (helper owns routes)")
		}
		if !strings.Contains(p.EngineConfig, p.Tun.Name) {
			return p, failf(CatProjectionInvalid, "engineConfig tun device must be %q", p.Tun.Name)
		}
	}
	return p, nil
}

func (p Projection) endpoint() netip.Addr { return netip.MustParseAddr(p.Endpoint) }

func (p Projection) dnsAddrs() []netip.Addr {
	var out []netip.Addr
	for _, d := range p.DNS {
		out = append(out, netip.MustParseAddr(d))
	}
	return out
}

func (p Projection) tunGateway4() netip.Addr {
	if p.Tun.Address4 == "" {
		return netip.Addr{}
	}
	return netip.MustParsePrefix(p.Tun.Address4).Addr()
}

func (p Projection) tunGateway6() netip.Addr {
	if p.Tun.Address6 == "" {
		return netip.Addr{}
	}
	return netip.MustParsePrefix(p.Tun.Address6).Addr()
}

// Process is the supervised engine subprocess (Mihomo).
type Process interface {
	// Start launches the process with config delivered over stdin.
	Start(ctx context.Context, config []byte) error
	// Healthy blocks until the controller answers or ctx/process ends.
	Healthy(ctx context.Context) error
	// Wait delivers the exit error exactly once.
	Wait() <-chan error
	// Stop terminates the process and waits for it to die.
	Stop(ctx context.Context) error
	PID() int
	Version() string
}

// TunDevice is the tunnel interface lifecycle.
type TunDevice interface {
	// Open brings the interface up (or waits for the engine to create
	// it) and returns its OS interface index.
	Open(ctx context.Context, cfg TunConfig) (int, error)
	Close() error
	IfIndex() int
}

// Gateway is the original route to the endpoint, discovered before the
// transaction so the bypass host route can pin it.
type Gateway struct {
	Addr    netip.Addr
	IfIndex int
}

// DiscoverGateway finds the current best route to endpoint.
type DiscoverGateway func(ctx context.Context, endpoint netip.Addr) (Gateway, error)

// Status is the honest session state.
type Status struct {
	State    string `json:"state"`
	Category string `json:"category,omitempty"`
	// Source is "grant" (account channel) or "subscription"
	// (engine.startLocal); empty when disconnected.
	Source      string `json:"source,omitempty"`
	GrantID     string `json:"grantId,omitempty"`
	Endpoint    string `json:"endpoint,omitempty"`
	SplitMode   string `json:"splitMode,omitempty"`
	TunIfIndex  int    `json:"tunIfIndex,omitempty"`
	EnginePID   int    `json:"enginePid,omitempty"`
	EngineVer   string `json:"engineVersion,omitempty"`
	Restarts    int    `json:"restarts,omitempty"`
	ConnectedAt int64  `json:"connectedAt,omitempty"`
	// DNSGuardArmed reports whether the WFP DNS leak guard is part
	// of the live plan. Always present (no omitempty): false while
	// connected means the ops gate FLYLINK_ALLOW_KILL_SWITCH=0
	// disabled all WFP for this connection — explicitly unguarded,
	// never silently assumed protected.
	DNSGuardArmed bool `json:"dnsGuardArmed"`
}

// Manager owns one tunnel session at a time.
type Manager struct {
	mu       sync.Mutex
	verifier *grant.Verifier
	epochs   grant.EpochStore // may be nil (tests)
	procFn   func() Process
	tunFn    func() TunDevice
	backend  nettx.Backend
	journal  nettx.Journal
	discover DiscoverGateway

	// AllowKillSwitch is the ops gate for ALL WFP (production wiring
	// sets it from FLYLINK_ALLOW_KILL_SWITCH, default on; =0 is the
	// emergency off switch). Gate open: the DNS leak guard arms for
	// every connection regardless of the user's kill-switch toggle,
	// and a projection asking for the kill switch gets it. Gate
	// closed: no WFP at all — a projection asking for the kill
	// switch is refused (never silently connected without requested
	// drop protection), and the DNS guard stays unarmed, which is
	// logged and reported as Status.DNSGuardArmed=false. On Windows
	// non-amd64 (WFP backend unsupported) the closed gate is the
	// only way to connect; with the gate open such a build fails
	// closed at the WFP step and rolls back.
	AllowKillSwitch bool
	// MaxRestarts bounds Mihomo crash restarts inside one session.
	MaxRestarts int
	// RestartBackoff is the delay before a crash restart.
	RestartBackoff time.Duration
	// HealthTimeout bounds each engine health wait.
	HealthTimeout time.Duration
	// Log receives redacted operational lines (never config/grant).
	Log func(string)

	state       string
	category    string
	source      string
	claims      grant.Claims
	projection  *Projection
	proc        Process
	tun         TunDevice
	tx          *nettx.Tx
	plan        nettx.Plan
	gateway     Gateway
	restarts    int
	connectedAt time.Time
	stopping    bool
	watchDone   chan struct{}
	recoveryErr error
}

type Deps struct {
	Verifier *grant.Verifier
	Epochs   grant.EpochStore
	Process  func() Process
	Tun      func() TunDevice
	Backend  nettx.Backend
	Journal  nettx.Journal
	Discover DiscoverGateway
	Log      func(string)
}

func NewManager(d Deps) *Manager {
	return &Manager{
		verifier: d.Verifier, epochs: d.Epochs, procFn: d.Process,
		tunFn: d.Tun, backend: d.Backend, journal: d.Journal,
		discover: d.Discover, Log: d.Log,
		MaxRestarts: 2, RestartBackoff: 500 * time.Millisecond,
		HealthTimeout: 15 * time.Second,
		state:         StateDisconnected,
	}
}

func (m *Manager) logf(format string, args ...any) {
	if m.Log != nil {
		m.Log(Redact(fmt.Sprintf(format, args...)))
	}
}

// SetRecoveryError records a failed startup Recover; Start refuses
// until recovery succeeds so new routes never pile onto stranded ones.
func (m *Manager) SetRecoveryError(err error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.recoveryErr = err
}

// Configured reports whether a Grant verifier is installed
// (provisioned or env-bootstrapped). Challenge/Start refuse with
// GRANT_NOT_CONFIGURED while false.
func (m *Manager) Configured() bool {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.verifier != nil
}

// Reconfigure swaps the Grant verifier after (re)provisioning: new
// key set (rotation) and/or device binding. It refuses while a
// session is CONNECTING/CONNECTED so a live tunnel never changes
// trust roots mid-flight, and it carries the revocation-epoch floors
// over so reprovisioning cannot roll revocation back. Any
// outstanding Challenge dies with the old verifier.
func (m *Manager) Reconfigure(v *grant.Verifier) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.state == StateConnected || m.state == StateConnecting {
		return failf("PROVISION_BUSY_CONNECTED", "state %s", m.state)
	}
	if v != nil && m.verifier != nil {
		v.RestoreEpochs(m.verifier.Epochs())
	}
	m.verifier = v
	return nil
}

// Challenge issues the next one-time Challenge for a Grant request.
func (m *Manager) Challenge() (grant.Challenge, error) {
	m.mu.Lock()
	v := m.verifier
	m.mu.Unlock()
	if v == nil {
		return grant.Challenge{}, failf(CatNotConfigured, "grant verifier not configured")
	}
	return v.NewChallenge()
}

func (m *Manager) Status() Status {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.statusLocked()
}

// Start runs the full connection sequence. Order: parse projection ->
// kill-switch gate -> verify+consume Grant (nine steps) -> discover
// gateway -> engine subprocess (stdin config) -> health -> TUN ->
// nettx transaction (bypass, tunnel routes, DNS, kill switch last).
// Any failure after the Grant is consumed rolls back in reverse order
// (kill switch off first via tx.Revert, then TUN, then process) and
// wipes the in-memory config. A fresh Challenge+Grant is required to
// retry; the consumed Grant is never reusable.
func (m *Manager) Start(ctx context.Context, grantToken string, staged []byte) (Status, error) {
	return m.start(ctx, grantToken, staged, false)
}

// StartLocal is the subscription-link channel: no Grant, but the
// projection must pass ValidateLocalProjection (single whitelisted
// proxy pinned to the endpoint, GLOBAL group, MATCH rule). The
// account channel above still requires a Grant; neither channel
// relaxes the other. CONNECTED is reported only after the same
// bring-up transaction as the Grant path.
func (m *Manager) StartLocal(ctx context.Context, staged []byte) (Status, error) {
	return m.start(ctx, "", staged, true)
}

func (m *Manager) start(ctx context.Context, grantToken string, staged []byte, local bool) (Status, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.state == StateConnected || m.state == StateConnecting {
		return m.statusLocked(), failf(CatAlreadyConnected, "state %s", m.state)
	}
	if m.recoveryErr != nil {
		m.logf("engine start refused category=%s detail=%v", CatRecoveryRequired, m.recoveryErr)
		return m.statusLocked(), failf(CatRecoveryRequired, "%v", m.recoveryErr)
	}
	if m.procFn == nil || m.tunFn == nil || m.backend == nil || m.discover == nil ||
		(!local && m.verifier == nil) {
		if local {
			return m.statusLocked(), failf(CatEngineNotConfigured, "engine session not configured on this helper")
		}
		return m.statusLocked(), failf(CatNotConfigured, "engine session not configured on this helper")
	}
	proj, err := ParseProjection(staged)
	if err != nil {
		return m.statusLocked(), err
	}
	if proj.KillSwitch && !m.AllowKillSwitch {
		return m.statusLocked(), failf(CatKillSwitchGate,
			"projection requests kill switch but helper gate is closed (not yet real-machine verified)")
	}
	var claims grant.Claims
	if local {
		if err := ValidateLocalProjection(proj); err != nil {
			m.category = CategoryOf(err)
			m.logf("engine startLocal refused category=%s detail=%v", m.category, err)
			return m.statusLocked(), err
		}
	} else {
		var err error
		claims, err = m.verifier.VerifyAndConsume(grantToken, staged)
		if err != nil {
			m.category = CategoryOf(err)
			m.logf("engine start refused category=%s detail=%v", m.category, err)
			return m.statusLocked(), err
		}
		if m.epochs != nil {
			if err := m.epochs.Save(m.verifier.Epochs()); err != nil {
				// Epoch floors not persisted: refuse rather than risk a
				// revocation rollback after restart.
				m.category = CatRecoveryRequired
				return m.statusLocked(), failf(CatRecoveryRequired, "persist epoch floors: %v", err)
			}
		}
	}
	m.state = StateConnecting
	m.category = ""
	if local {
		m.source = "subscription"
	} else {
		m.source = "grant"
	}
	m.claims = claims
	m.restarts = 0
	m.stopping = false
	projCopy := proj
	m.projection = &projCopy

	if err := m.bringUpLocked(ctx); err != nil {
		m.teardownLocked(ctx, "start-failed")
		m.state = StateFailed
		m.category = CategoryOf(err)
		if m.category == "" {
			m.category = CatStartFailed
		}
		m.logf("engine start failed category=%s detail=%v", m.category, err)
		return m.statusLocked(), err
	}
	m.state = StateConnected
	m.connectedAt = time.Now()
	m.watchDone = make(chan struct{})
	go m.watch(m.proc, m.watchDone)
	m.logf("engine connected source=%s grant=%s endpoint=%s tunIf=%d pid=%d",
		m.source, claims.GrantID, proj.Endpoint, m.tun.IfIndex(), m.proc.PID())
	return m.statusLocked(), nil
}

// bringUpLocked starts process/TUN/transaction. Caller holds mu and
// rolls back via teardownLocked on error.
func (m *Manager) bringUpLocked(ctx context.Context) error {
	proj := m.projection
	gw, err := m.discover(ctx, proj.endpoint())
	if err != nil {
		return failf(CatGateway, "%v", err)
	}
	if IsOtherTunGateway(gw.Addr) {
		// Another TUN proxy (e.g. Clash/mihomo 198.18.0.0/15) owns the
		// default route: pinning the bypass into it breaks the session
		// and leaves residue. Refuse before touching anything.
		return failf(CatOtherTun,
			"gateway %s is another TUN proxy; close its TUN mode first", gw.Addr)
	}
	m.gateway = gw

	m.proc = m.procFn()
	m.tun = m.tunFn()
	if proj.Tun.Mode == "helper" {
		// Helper-owned Wintun session first; the packet sink is wired
		// by the TunDevice implementation. Stock Mihomo cannot consume
		// an external packet stream, so the default device refuses.
		if _, err := m.tun.Open(ctx, proj.Tun); err != nil {
			return err // category set by device (TUN_MODE_UNSUPPORTED/TUN_FAILED)
		}
	}
	if err := m.proc.Start(ctx, []byte(proj.EngineConfig)); err != nil {
		return err
	}
	hctx, cancel := context.WithTimeout(ctx, m.HealthTimeout)
	err = m.proc.Healthy(hctx)
	cancel()
	if err != nil {
		return failf(CatHealthFailed, "%v", err)
	}
	if proj.Tun.Mode == "engine" {
		if _, err := m.tun.Open(ctx, proj.Tun); err != nil {
			return failf(CatTunFailed, "%v", err)
		}
	}
	return m.applyTxLocked(ctx)
}

func (m *Manager) applyTxLocked(ctx context.Context) error {
	proj := m.projection
	if !m.AllowKillSwitch {
		// Ops emergency gate closed: connect with no WFP at all.
		// Say so plainly — DNS leak protection is OFF for this
		// connection (also Status.DNSGuardArmed=false).
		m.logf("engine dns guard NOT armed: FLYLINK_ALLOW_KILL_SWITCH=0 ops gate closed, WFP disabled, DNS leak protection off for this connection")
	}
	plan := nettx.BuildPlan(proj.endpoint(), m.gateway.Addr, m.gateway.IfIndex,
		proj.tunGateway4(), proj.tunGateway6(), m.tun.IfIndex(),
		proj.dnsAddrs(), proj.KillSwitch && m.AllowKillSwitch, m.AllowKillSwitch)
	plan.KillSwitch.AllowLAN = proj.AllowLAN
	m.plan = plan // status reports this session's guard state, never a stale plan
	tx, err := nettx.New(m.backend, m.journal, plan)
	if err != nil {
		return failf(CatNetTx, "plan: %v", err)
	}
	if err := tx.Apply(ctx); err != nil {
		// Apply already rolled back in reverse order.
		return failf(CatNetTx, "%v", err)
	}
	m.tx = tx
	return nil
}

// teardownLocked reverses bring-up: kill switch/DNS/routes first
// (tx.Revert), then process, then TUN adapter, then config wipe.
// Residue errors are joined and logged; state still leaves CONNECTED.
func (m *Manager) teardownLocked(ctx context.Context, reason string) error {
	var errs []error
	if m.tx != nil {
		if err := m.tx.Revert(ctx); err != nil {
			errs = append(errs, fmt.Errorf("nettx revert: %w", err))
		}
		m.tx = nil
	}
	if m.proc != nil {
		if err := m.proc.Stop(ctx); err != nil {
			errs = append(errs, fmt.Errorf("engine stop: %w", err))
		}
		m.proc = nil
	}
	if m.tun != nil {
		if err := m.tun.Close(); err != nil {
			errs = append(errs, fmt.Errorf("tun close: %w", err))
		}
		m.tun = nil
	}
	if m.projection != nil {
		// Wipe the in-memory config copy; the staged bytes are wiped
		// by the IPC layer after Start returns.
		m.projection.EngineConfig = ""
		m.projection = nil
	}
	m.connectedAt = time.Time{}
	m.plan = nettx.Plan{}
	if len(errs) > 0 {
		m.logf("teardown (%s) residue errors: %v", reason, errors.Join(errs...))
		return errors.Join(errs...)
	}
	m.logf("teardown (%s) clean, residue zero", reason)
	return nil
}

// stopLocked tears the session down; caller holds m.mu. State
// leaves CONNECTED/CONNECTING even when teardown reports residue
// errors (they are logged inside teardownLocked).
func (m *Manager) stopLocked(ctx context.Context, reason string) error {
	if m.state == StateDisconnected {
		return nil
	}
	m.stopping = true
	prev := m.state
	m.state = StateDisconnecting
	err := m.teardownLocked(ctx, reason)
	m.state = StateDisconnected
	m.category = ""
	m.source = ""
	m.claims = grant.Claims{}
	m.logf("engine stopped reason=%s from=%s", reason, prev)
	return err
}

// Stop disconnects in reverse order and is idempotent. It is also the
// client-killed recovery path: the pipe layer calls Stop when the
// controlling client disconnects, restoring pre-connection routing.
func (m *Manager) Stop(ctx context.Context, reason string) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.stopLocked(ctx, reason)
}

// StopForUpdate atomically samples the tunnel state, runs
// beforeStop with the verdict (the updater writes/clears
// its reconnect marker there; an error aborts with the
// tunnel untouched), then stops the tunnel -- all under
// the manager lock, so no start/stop can interleave between
// the sample and the stop. Separate Status()+Stop() calls
// raced: a tunnel started in between was torn down with no
// marker, and a deliberate disconnect in between left a
// due marker that auto-connected the user afterwards.
// beforeStop must not call back into the Manager.
func (m *Manager) StopForUpdate(ctx context.Context,
	beforeStop func(wasConnected bool) error) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	wasConnected := m.state == StateConnected ||
		m.state == StateConnecting
	if beforeStop != nil {
		if err := beforeStop(wasConnected); err != nil {
			return err
		}
	}
	return m.stopLocked(ctx, "silent-update")
}

// StopDeliberate stops the tunnel and runs clearMarker (the
// updater deleting its service reconnect marker) as one atomic
// step under the same manager lock StopForUpdate holds while it
// samples state and writes that marker. The two therefore
// serialize, and neither order can leave a due marker behind a
// deliberate disconnect:
//
//   - StopDeliberate first: the tunnel is down before
//     StopForUpdate samples, so the update sees wasConnected=false
//     and clears instead of writing a marker.
//   - StopForUpdate first: its marker is already on disk when
//     clearMarker runs here, so the clear deletes that exact
//     marker (the tunnel is already down; stopLocked is a no-op
//     but the clear still runs).
//
// The previous shape -- GUI clears markers, then engine.stop,
// with the server-side clear after Stop released the lock --
// raced: the GUI clear snapshotted before the update wrote its
// marker, the queued stop then no-opped on the already-down
// tunnel, and the fresh marker auto-connected a user who had
// just deliberately disconnected. Rollback and node-switch
// stops keep using plain Stop, so a pending post-update
// reconnect survives those. clearMarker must not call back into
// the Manager. The returned error is clearMarker's: teardown
// residue is logged and state is DISCONNECTED regardless, but a
// failed marker clear must reach the caller so it can keep its
// consumed record and retry.
func (m *Manager) StopDeliberate(ctx context.Context,
	clearMarker func() error) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	_ = m.stopLocked(ctx, "client-stop")
	if clearMarker == nil {
		return nil
	}
	return clearMarker()
}

func (m *Manager) statusLocked() Status {
	st := Status{State: m.state, Category: m.category, Source: m.source, Restarts: m.restarts}
	if m.state == StateConnected || m.state == StateConnecting {
		st.GrantID = m.claims.GrantID
		if m.projection != nil {
			st.Endpoint = m.projection.Endpoint
			st.SplitMode = m.projection.SplitMode
		}
		if m.tun != nil {
			st.TunIfIndex = m.tun.IfIndex()
		}
		if m.proc != nil {
			st.EnginePID = m.proc.PID()
			st.EngineVer = m.proc.Version()
		}
		if !m.connectedAt.IsZero() {
			st.ConnectedAt = m.connectedAt.Unix()
		}
		st.DNSGuardArmed = m.plan.KillSwitch.DNSGuard
	}
	return st
}

// watch supervises the engine process. An unexpected exit while
// CONNECTED restarts Mihomo in place (routes/DNS/kill switch stay
// applied, so traffic stays fail-closed during the gap) up to
// MaxRestarts; beyond that the whole session is torn down in reverse
// order and state becomes FAILED with a category — never a silent
// half-connected state.
func (m *Manager) watch(proc Process, done chan struct{}) {
	defer close(done)
	err := <-proc.Wait()
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.stopping || m.state != StateConnected || m.proc != proc {
		return // normal stop, or a newer process already replaced it
	}
	m.logf("engine process exited unexpectedly: %v", err)
	ctx := context.Background()
	for m.restarts < m.MaxRestarts {
		m.restarts++
		if m.RestartBackoff > 0 {
			time.Sleep(m.RestartBackoff)
		}
		if m.stopping || m.state != StateConnected {
			return
		}
		np := m.procFn()
		if err := np.Start(ctx, []byte(m.projection.EngineConfig)); err != nil {
			m.logf("engine restart %d start failed: %v", m.restarts, err)
			continue
		}
		hctx, cancel := context.WithTimeout(ctx, m.HealthTimeout)
		herr := np.Healthy(hctx)
		cancel()
		if herr != nil {
			m.logf("engine restart %d health failed: %v", m.restarts, herr)
			_ = np.Stop(ctx)
			continue
		}
		oldIf := m.tun.IfIndex()
		newIf, err := m.tun.Open(ctx, m.projection.Tun)
		if err != nil {
			m.logf("engine restart %d tun failed: %v", m.restarts, err)
			_ = np.Stop(ctx)
			continue
		}
		m.proc = np
		if newIf != oldIf {
			// Adapter recreated with a new index: tunnel routes point
			// at the dead interface. Rebuild the transaction (kill
			// switch drops only inside this rebuild; documented gap).
			if m.tx != nil {
				_ = m.tx.Revert(ctx)
				m.tx = nil
			}
			if err := m.applyTxLocked(ctx); err != nil {
				m.logf("engine restart %d nettx rebuild failed: %v", m.restarts, err)
				break
			}
		}
		m.logf("engine restarted attempt=%d pid=%d tunIf=%d", m.restarts, np.PID(), newIf)
		go m.watch(np, make(chan struct{}))
		return
	}
	// Restarts exhausted: full reverse teardown, honest FAILED.
	m.stopping = true
	_ = m.teardownLocked(ctx, "engine-crash")
	m.state = StateFailed
	m.category = CatStartFailed
	m.source = ""
	m.claims = grant.Claims{}
}

// HandleNetworkChange reacts to a physical network change (Wi-Fi <->
// wired) or sleep/wake revalidation: if the best gateway to the
// endpoint moved, the bypass host route is moved first (new route
// added before the old is deleted, journal updated) so endpoint
// traffic never falls into the tunnel. Tunnel routes/DNS/kill switch
// are untouched. Real-machine sleep/switch behaviour is unproven;
// this logic is isolation-tested with fakes.
func (m *Manager) HandleNetworkChange(ctx context.Context) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.state != StateConnected {
		return nil
	}
	gw, err := m.discover(ctx, m.projection.endpoint())
	if err != nil {
		return failf(CatGateway, "revalidate after network change: %v", err)
	}
	if gw == m.gateway {
		m.logf("network change: gateway unchanged %s if %d", gw.Addr, gw.IfIndex)
		return nil
	}
	old := m.plan
	newPlan := old
	bypass := *old.Bypass
	bypass.Gateway = gw.Addr
	bypass.IfIndex = gw.IfIndex
	newPlan.Bypass = &bypass
	if err := newPlan.Validate(); err != nil {
		return failf(CatNetTx, "new bypass plan: %v", err)
	}
	if err := m.backend.AddRoute(ctx, bypass); err != nil {
		return failf(CatNetTx, "add new bypass: %v", err)
	}
	if err := m.backend.DeleteRoute(ctx, *old.Bypass); err != nil {
		// Keep both routes rather than none; journal records the new
		// plan and Recover deletes by plan, so also try to remove the
		// new one to restore the journaled state exactly.
		_ = m.backend.DeleteRoute(ctx, bypass)
		return failf(CatNetTx, "delete old bypass: %v", err)
	}
	m.plan = newPlan
	m.gateway = gw
	if m.tx != nil {
		// Re-journal + retarget teardown at the new bypass route.
		if err := m.tx.ReplacePlan(newPlan); err != nil {
			return failf(CatNetTx, "journal after bypass move: %v", err)
		}
	}
	m.logf("network change: bypass moved to %s if %d", gw.Addr, gw.IfIndex)
	return nil
}

// HandleWake revalidates the session after sleep/wake: engine health
// and TUN presence. A dead engine is handled by the crash watcher; a
// vanished TUN interface tears the session down honestly instead of
// reporting CONNECTED over a dead data plane.
func (m *Manager) HandleWake(ctx context.Context) error {
	m.mu.Lock()
	connected := m.state == StateConnected
	proc, tun := m.proc, m.tun
	m.mu.Unlock()
	if !connected {
		return nil
	}
	hctx, cancel := context.WithTimeout(ctx, m.HealthTimeout)
	err := proc.Healthy(hctx)
	cancel()
	if err != nil {
		m.logf("wake: engine unhealthy (%v); crash watcher owns restart/teardown", err)
		return failf(CatHealthFailed, "after wake: %v", err)
	}
	if tun.IfIndex() <= 0 {
		_ = m.Stop(ctx, "wake-tun-gone")
		return failf(CatTunFailed, "tun interface gone after wake; session torn down")
	}
	return m.HandleNetworkChange(ctx)
}

// IsOtherTunGateway reports whether addr is in 198.18.0.0/15, the
// benchmarking range mihomo/Clash TUN interfaces use for their
// gateway (198.18.0.1/30). A best route via such a gateway means
// another TUN proxy owns the default route.
func IsOtherTunGateway(addr netip.Addr) bool {
	return netip.PrefixFrom(netip.AddrFrom4([4]byte{198, 18, 0, 0}), 15).Contains(addr)
}
