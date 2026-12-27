// Package ipc is the formal Windows engine-helper half of IPC-01
// (04-ipc-contracts.md), adopted from the poc/engine-helper contract model
// after review and extended with server-issued sessions and honest engine
// state. It is platform-independent logic; the Named Pipe transport and
// Win32 identity collection live in cmd/flylink-engine (pipe_windows.go).
//
// Honest-state rule: engine.start reports CONNECTED only after the
// Grant verified (nine steps), the engine subprocess is healthy, the
// TUN interface exists and the route/DNS/kill-switch transaction
// applied. Without a Grant it is GRANT_INVALID; with an invalid Grant
// it is the verification category; with no engine configured on this
// helper it is GRANT_NOT_CONFIGURED. Status always relays the real
// session state, never a simulated one.
package ipc

import (
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"strings"
	"sync"

	"flylink/windows-helper/internal/engine"
	"flylink/windows-helper/internal/provision"
	"flylink/windows-helper/internal/update"
)

const (
	MaxMessageBytes = 64 << 10
	MaxConfigBytes  = 2 << 20
	MaxChunkBytes   = 32 << 10
	SupportedV      = 1
	ServiceName     = "flylink-engine"
	DefaultPipeName = "flylink-engine-v1"
)

var Whitelist = map[string]bool{
	"ipc.hello": true, "config.begin": true, "config.chunk": true,
	"config.commit": true, "config.abort": true, "grant.challenge": true,
	"engine.start": true, "engine.stop": true, "engine.status": true,
	// Subscription-link mode: locally generated single-node
	// projection, no Grant; whitelist-validated in engine.
	"engine.startLocal": true,
	"engine.subscribe":  true, "engine.diagnostics": true,
	"engine.traffic": true,
	// Provisioning (BE-GRANT-01 config delivery): the client triggers
	// and proves device-key possession; issuer/keys/paths are never
	// accepted from the pipe (see internal/provision).
	"helper.provisionChallenge": true, "helper.provision": true,
	"helper.provisionStatus": true,
	// Silent update (Yi 2026-12-24): payload is only a version
	// number; origin/asset/paths/args are fixed in internal/update.
	"helper.update": true, "helper.updateStatus": true,
	// Reconnect-marker clear: the marker lives in the
	// SYSTEM-owned update dir the GUI cannot write, so the
	// GUI asks the service to delete it once the tunnel is
	// confirmed back / on deliberate disconnect / before a
	// passive install that must not auto-connect. No payload:
	// there is exactly one marker and its path is fixed here.
	"helper.clearReconnectMarker": true,
}

// Provisioner is the shared provisioning service (one per helper
// process). Nil means this build has no provisioning wired; the
// provision types then refuse with GRANT_NOT_CONFIGURED.
// Updater is the silent-update service (one per helper process).
type Updater interface {
	Start(version string) (update.Status, error)
	Status() update.Status
	ClearReconnectMarker() error
	ClearReconnectMarkerIf(version string,
		writtenAtMs int64) (bool, error)
}

type Provisioner interface {
	NewChallenge() (provision.Challenge, error)
	Provision(ctx context.Context, req provision.Request) (provision.Status, error)
	Status() provision.Status
}

type Envelope struct {
	V         int             `json:"v"`
	ID        string          `json:"id"`
	Type      string          `json:"type"`
	SessionID string          `json:"sessionId,omitempty"`
	TS        int64           `json:"ts"`
	Payload   json.RawMessage `json:"payload,omitempty"`
	OK        *bool           `json:"ok,omitempty"`
	Error     *Err            `json:"error,omitempty"`
}

type Err struct {
	Code      string `json:"code"`
	Message   string `json:"message"`
	Retryable bool   `json:"retryable"`
}

func fail(id, typ, sess, code string) Envelope {
	f := false
	return Envelope{V: SupportedV, ID: id, Type: typ + ".result", SessionID: sess,
		OK: &f, Error: &Err{Code: code, Message: strings.ToLower(code)}}
}

func ok(id, typ, sess string, payload any) Envelope {
	t := true
	b, _ := json.Marshal(payload)
	return Envelope{V: SupportedV, ID: id, Type: typ + ".result", SessionID: sess,
		OK: &t, Payload: b}
}

type upload struct {
	ownerSID  string
	total     int
	sha       string
	buf       []byte
	nextSeq   int
	committed bool
	consumed  bool
}

// Server serves one pipe connection (one epoch). A reconnect creates a new
// Server with a new epoch and a fresh server-issued session, so captured
// frames from a previous connection are rejected on session mismatch and
// (epoch,id) dedup never carries across connections.
type Server struct {
	mu        sync.Mutex
	epoch     uint64
	ident     Identity
	pid       int
	seen      map[string]Envelope
	helloed   bool
	sessionID string
	uploads   map[string]*upload
	staged    map[string]*upload
	seq       int
	// engine is the shared tunnel session manager (one per helper
	// process, across pipe connections). Nil means this helper has no
	// grant/engine configuration and start refuses honestly.
	engine *engine.Manager
	// provisioner is shared across pipe connections like engine.
	provisioner Provisioner
	updater     Updater
	// binaries reports controlled-path Mihomo/Wintun presence for
	// provisionStatus/diagnostics; set by cmd wiring. Nil => unknown.
	binaries func() map[string]any
	// StartExecutions counts engine.start calls that actually brought
	// a session up; replay must never bump it.
	StartExecutions int
}

// SetEngine wires the shared session manager into this connection.
func (s *Server) SetEngine(m *engine.Manager) { s.engine = m }

// SetProvisioner wires the shared provisioning service.
func (s *Server) SetProvisioner(p Provisioner) { s.provisioner = p }

// SetUpdater wires the silent-update service.
func (s *Server) SetUpdater(u Updater) { s.updater = u }

// SetBinariesReporter wires controlled-path binary presence reporting
// (presence + sha256 only, never paths from the client).
func (s *Server) SetBinariesReporter(fn func() map[string]any) { s.binaries = fn }

func (s *Server) provisioned() bool {
	if s.provisioner != nil {
		return s.provisioner.Status().Provisioned
	}
	return s.engine != nil && s.engine.Configured()
}

func (s *Server) state() string {
	if s.engine == nil {
		return engine.StateDisconnected
	}
	return s.engine.Status().State
}

func NewServer(epoch uint64, ident Identity, servicePID int) *Server {
	return &Server{
		epoch: epoch, ident: ident, pid: servicePID,
		seen: map[string]Envelope{}, uploads: map[string]*upload{},
		staged: map[string]*upload{},
	}
}

// SessionID returns the server-issued session once hello succeeded.
func (s *Server) SessionID() string {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.sessionID
}

// Handle processes one raw frame. Returns (response, disconnect).
func (s *Server) Handle(raw []byte) (Envelope, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if len(raw) > MaxMessageBytes {
		return fail("", "ipc", "", "IPC_MESSAGE_TOO_LARGE"), true
	}
	var e Envelope
	if json.Unmarshal(raw, &e) != nil || e.ID == "" || e.Type == "" {
		return fail(e.ID, "ipc", e.SessionID, "IPC_BAD_REQUEST"), false
	}
	if e.V != SupportedV {
		return fail(e.ID, e.Type, e.SessionID, "IPC_VERSION_UNSUPPORTED"), true
	}
	if !Whitelist[e.Type] {
		return fail(e.ID, e.Type, e.SessionID, "IPC_UNKNOWN_TYPE"), false
	}
	// (epoch,id) dedup: replay inside a connection returns the first
	// result and never re-executes side effects (nine-item #9).
	key := fmt.Sprintf("%d/%s", s.epoch, e.ID)
	if prev, dup := s.seen[key]; dup {
		return prev, false
	}
	resp := s.dispatch(e)
	s.seen[key] = resp
	return resp, false
}

func (s *Server) dispatch(e Envelope) Envelope {
	// Reject arbitrary path/command/url parameters anywhere in payload
	// (nine-item #8); no side effects on rejection.
	low := strings.ToLower(string(e.Payload))
	for _, bad := range []string{`"path"`, `"command"`, `"cmd"`, `"url"`, `"executable"`, `"shell"`} {
		if strings.Contains(low, bad) {
			return fail(e.ID, e.Type, e.SessionID, "IPC_BAD_REQUEST")
		}
	}
	if e.Type == "ipc.hello" {
		if s.helloed {
			return fail(e.ID, e.Type, e.SessionID, "IPC_BAD_REQUEST")
		}
		s.helloed = true
		s.seq++
		s.sessionID = fmt.Sprintf("sess-%d-%d", s.epoch, s.seq)
		return ok(e.ID, e.Type, s.sessionID, map[string]any{
			"service":     ServiceName,
			"pid":         s.pid,
			"supported":   []int{SupportedV},
			"sessionId":   s.sessionID,
			"state":       s.state(),
			"provisioned": s.provisioned(),
		})
	}
	if !s.helloed {
		return fail(e.ID, e.Type, e.SessionID, "IPC_BAD_REQUEST")
	}
	// Every post-hello frame must carry the server-issued session; a
	// captured frame replayed after reconnect (new epoch/session) dies
	// here (nine-item #6/#9).
	if e.SessionID != s.sessionID {
		return fail(e.ID, e.Type, e.SessionID, "IPC_UNAUTHORIZED")
	}
	sess := s.sessionID
	switch e.Type {
	case "helper.provisionChallenge":
		if s.provisioner == nil {
			return fail(e.ID, e.Type, sess, engine.CatNotConfigured)
		}
		c, err := s.provisioner.NewChallenge()
		if err != nil {
			return fail(e.ID, e.Type, sess, "PROVISION_CHALLENGE_INVALID")
		}
		return ok(e.ID, e.Type, sess, map[string]any{
			"challengeId": c.ID, "challengeNonce": c.Nonce,
			"expires_at_ms": c.ExpiresAtMs,
		})
	case "helper.provision":
		if s.provisioner == nil {
			return fail(e.ID, e.Type, sess, engine.CatNotConfigured)
		}
		var req provision.Request
		dec := json.NewDecoder(strings.NewReader(string(e.Payload)))
		dec.DisallowUnknownFields()
		if err := dec.Decode(&req); err != nil {
			// Unknown fields (issuer/keys/path smuggling) refuse whole.
			return fail(e.ID, e.Type, sess, provision.CatInvalid)
		}
		st, err := s.provisioner.Provision(context.Background(), req)
		if err != nil {
			code := provision.CategoryOf(err)
			if code == "" {
				code = provision.CatInvalid
			}
			return fail(e.ID, e.Type, sess, code)
		}
		return ok(e.ID, e.Type, sess, s.provisionStatusPayload(st))
	case "helper.provisionStatus":
		if s.provisioner == nil {
			return ok(e.ID, e.Type, sess, map[string]any{
				"provisioned": s.provisioned(), "state": s.state(),
			})
		}
		return ok(e.ID, e.Type, sess,
			s.provisionStatusPayload(s.provisioner.Status()))
	case "grant.challenge":
		if s.engine == nil {
			return fail(e.ID, e.Type, sess, engine.CatNotConfigured)
		}
		c, err := s.engine.Challenge()
		if err != nil {
			return fail(e.ID, e.Type, sess, categoryOf(err))
		}
		return ok(e.ID, e.Type, sess, map[string]any{
			"session_id":      c.SessionID,
			"challenge_id":    c.ID,
			"challenge_nonce": c.Nonce,
			"expires_at_ms":   c.ExpiresAt * 1000,
		})
	case "config.begin":
		var p struct {
			TotalBytes int    `json:"totalBytes"`
			SHA256     string `json:"sha256"`
		}
		if json.Unmarshal(e.Payload, &p) != nil || p.TotalBytes <= 0 ||
			p.TotalBytes > MaxConfigBytes || len(p.SHA256) != 64 {
			return fail(e.ID, e.Type, sess, "CONFIG_UPLOAD_INVALID")
		}
		s.seq++
		id := fmt.Sprintf("stg-%d-%d", s.epoch, s.seq)
		s.uploads[id] = &upload{ownerSID: s.ident.SID, total: p.TotalBytes, sha: p.SHA256}
		return ok(e.ID, e.Type, sess, map[string]any{
			"stagingId": id, "maxChunk": MaxChunkBytes,
		})
	case "config.chunk":
		var p struct {
			StagingID string `json:"stagingId"`
			Seq       int    `json:"seq"`
			Data      string `json:"data"`
		}
		_ = json.Unmarshal(e.Payload, &p)
		u := s.uploads[p.StagingID]
		data, err := base64.StdEncoding.DecodeString(p.Data)
		if u == nil || u.ownerSID != s.ident.SID || err != nil || p.Seq != u.nextSeq ||
			len(data) > MaxChunkBytes || len(u.buf)+len(data) > u.total {
			delete(s.uploads, p.StagingID) // disorder voids whole upload
			return fail(e.ID, e.Type, sess, "CONFIG_UPLOAD_INVALID")
		}
		u.buf = append(u.buf, data...)
		u.nextSeq++
		return ok(e.ID, e.Type, sess, map[string]any{"seq": p.Seq})
	case "config.commit":
		var p struct {
			StagingID string `json:"stagingId"`
		}
		_ = json.Unmarshal(e.Payload, &p)
		u := s.uploads[p.StagingID]
		if u == nil || u.ownerSID != s.ident.SID {
			return fail(e.ID, e.Type, sess, "CONFIG_UPLOAD_INVALID")
		}
		sum := sha256.Sum256(u.buf)
		if len(u.buf) != u.total || hex.EncodeToString(sum[:]) != strings.ToLower(u.sha) {
			delete(s.uploads, p.StagingID)
			return fail(e.ID, e.Type, sess, "CONFIG_DIGEST_MISMATCH")
		}
		u.committed = true
		s.staged[p.StagingID] = u
		delete(s.uploads, p.StagingID)
		return ok(e.ID, e.Type, sess, map[string]any{"stagedConfigRef": p.StagingID})
	case "config.abort":
		var p struct {
			StagingID string `json:"stagingId"`
		}
		_ = json.Unmarshal(e.Payload, &p)
		delete(s.uploads, p.StagingID)
		if u := s.staged[p.StagingID]; u != nil {
			wipe(u.buf)
			delete(s.staged, p.StagingID)
		}
		return ok(e.ID, e.Type, sess, map[string]any{})
	case "engine.start":
		var p struct {
			StagedConfigRef string `json:"stagedConfigRef"`
			Grant           string `json:"grant"`
			// Accepted for client compatibility and ignored: the
			// helper consumes its own Challenge inside Grant
			// verification (step 6); the client copy is not trusted.
			ChallengeID    string `json:"challenge_id"`
			ChallengeNonce string `json:"challenge_nonce"`
		}
		_ = json.Unmarshal(e.Payload, &p)
		if p.Grant == "" { // production: grant mandatory (04 §2.2.4)
			return fail(e.ID, e.Type, sess, "GRANT_INVALID")
		}
		u := s.staged[p.StagedConfigRef]
		if u == nil || u.ownerSID != s.ident.SID || u.consumed {
			return fail(e.ID, e.Type, sess, "CONFIG_INVALID")
		}
		if s.engine == nil {
			return fail(e.ID, e.Type, sess, engine.CatNotConfigured)
		}
		st, err := s.engine.Start(context.Background(), p.Grant, u.buf)
		if err != nil {
			// Grant/config rejection categories pass through so the UI
			// can distinguish authorization refusal from node failure.
			// The staged config is kept for a retry with a fresh
			// Challenge+Grant unless the session actually started.
			return fail(e.ID, e.Type, sess, categoryOf(err))
		}
		u.consumed = true
		wipe(u.buf)
		delete(s.staged, p.StagedConfigRef)
		s.StartExecutions++
		return ok(e.ID, e.Type, sess, statusPayload(st))
	case "engine.startLocal":
		var p struct {
			StagedConfigRef string `json:"stagedConfigRef"`
			Source          string `json:"source"`
		}
		dec := json.NewDecoder(strings.NewReader(string(e.Payload)))
		dec.DisallowUnknownFields()
		if err := dec.Decode(&p); err != nil || p.Source != "subscription" {
			// A grant (or anything else) smuggled into the local
			// channel refuses whole; the channels never mix.
			return fail(e.ID, e.Type, sess, engine.CatLocalConfigInvalid)
		}
		u := s.staged[p.StagedConfigRef]
		if u == nil || u.ownerSID != s.ident.SID || u.consumed {
			return fail(e.ID, e.Type, sess, "CONFIG_INVALID")
		}
		if s.engine == nil {
			return fail(e.ID, e.Type, sess, engine.CatEngineNotConfigured)
		}
		st, err := s.engine.StartLocal(context.Background(), u.buf)
		if err != nil {
			return fail(e.ID, e.Type, sess, categoryOf(err))
		}
		u.consumed = true
		wipe(u.buf)
		delete(s.staged, p.StagedConfigRef)
		s.StartExecutions++
		return ok(e.ID, e.Type, sess, statusPayload(st))
	case "helper.update":
		if s.updater == nil {
			return fail(e.ID, e.Type, sess, "UPDATE_NOT_CONFIGURED")
		}
		var p struct {
			Version string `json:"version"`
		}
		dec := json.NewDecoder(strings.NewReader(string(e.Payload)))
		dec.DisallowUnknownFields()
		if err := dec.Decode(&p); err != nil {
			return fail(e.ID, e.Type, sess, "UPDATE_VERSION_INVALID")
		}
		st, err := s.updater.Start(p.Version)
		if err != nil {
			return fail(e.ID, e.Type, sess, err.Error())
		}
		return ok(e.ID, e.Type, sess, st)
	case "helper.updateStatus":
		if s.updater == nil {
			return ok(e.ID, e.Type, sess, update.Status{State: "idle", Percent: -1})
		}
		return ok(e.ID, e.Type, sess, s.updater.Status())
	case "helper.clearReconnectMarker":
		// Optional identity (version + writtenAtMs): the GUI
		// names the exact marker instance it consumed, so a
		// pending-clear retry can never delete a newer
		// cycle's marker. No identity = legacy unconditional
		// clear (older GUI).
		var p struct {
			Version     string `json:"version"`
			WrittenAtMs int64  `json:"writtenAtMs"`
		}
		if len(e.Payload) > 0 {
			dec := json.NewDecoder(strings.NewReader(string(e.Payload)))
			dec.DisallowUnknownFields()
			if err := dec.Decode(&p); err != nil {
				return fail(e.ID, e.Type, sess, "IPC_BAD_REQUEST")
			}
		}
		if s.updater == nil {
			// No updater wired means no service marker can
			// exist; clearing is trivially done.
			return ok(e.ID, e.Type, sess, map[string]any{"cleared": true})
		}
		if p.Version != "" {
			cleared, err := s.updater.ClearReconnectMarkerIf(
				p.Version, p.WrittenAtMs)
			if err != nil {
				return fail(e.ID, e.Type, sess,
					"UPDATE_MARKER_CLEAR_FAILED")
			}
			// cleared=false: the marker on disk is a newer
			// cycle's; it stays, the retry is done.
			return ok(e.ID, e.Type, sess,
				map[string]any{"cleared": cleared})
		}
		if err := s.updater.ClearReconnectMarker(); err != nil {
			// Never report cleared when the marker may
			// still be due: the GUI keeps its consumed
			// record and retries instead.
			return fail(e.ID, e.Type, sess,
				"UPDATE_MARKER_CLEAR_FAILED")
		}
		return ok(e.ID, e.Type, sess, map[string]any{"cleared": true})
	case "engine.stop":
		// clearReconnectMarker is set only by deliberate
		// user disconnect paths (power button, tray,
		// logout): the user just chose to be disconnected,
		// so a leftover update marker must not auto-connect
		// them on the next GUI launch. Rollback stops after
		// a failed connect and node-switch stops do not set
		// it, so a pending post-update reconnect survives
		// those.
		var p struct {
			ClearReconnectMarker bool `json:"clearReconnectMarker"`
		}
		if len(e.Payload) > 0 {
			dec := json.NewDecoder(strings.NewReader(string(e.Payload)))
			dec.DisallowUnknownFields()
			if err := dec.Decode(&p); err != nil {
				return fail(e.ID, e.Type, sess, "IPC_BAD_REQUEST")
			}
		}
		if p.ClearReconnectMarker && s.updater != nil &&
			s.engine != nil {
			// Stop + service-marker clear as one atomic
			// step under the engine manager lock -- the
			// same lock the silent update holds while it
			// samples state and writes the marker
			// (StopForUpdate). Clearing after Stop
			// released the lock raced an update that
			// wrote a fresh marker between the GUI's
			// pre-stop clear snapshot and this stop: the
			// stop no-opped on the already-down tunnel
			// and the new marker stayed due, auto-
			// connecting a user who had just deliberately
			// disconnected.
			if err := s.engine.StopDeliberate(
				context.Background(),
				s.updater.ClearReconnectMarker); err != nil {
				return fail(e.ID, e.Type, sess,
					"UPDATE_MARKER_CLEAR_FAILED")
			}
		} else {
			if s.engine != nil {
				_ = s.engine.Stop(context.Background(),
					"client-stop")
			}
			if p.ClearReconnectMarker && s.updater != nil {
				// No engine wired: no StopForUpdate can
				// write a marker either, so a plain
				// clear cannot race one.
				if err := s.updater.ClearReconnectMarker(); err != nil {
					return fail(e.ID, e.Type, sess,
						"UPDATE_MARKER_CLEAR_FAILED")
				}
			}
		}
		return ok(e.ID, e.Type, sess, map[string]any{"state": s.state()})
	case "engine.status", "engine.subscribe":
		if s.engine == nil {
			return ok(e.ID, e.Type, sess, map[string]any{"state": engine.StateDisconnected})
		}
		return ok(e.ID, e.Type, sess, statusPayload(s.engine.Status()))
	case "engine.traffic":
		// Real TUN octet counters for home speed curve (Yi
		// concept); no TUN -> zeros, never simulated.
		rx, tx, ifIndex := uint64(0), uint64(0), 0
		if s.engine != nil {
			ifIndex = s.engine.Status().TunIfIndex
			rx, tx, _ = engine.TrafficCounters(ifIndex)
		}
		return ok(e.ID, e.Type, sess, map[string]any{
			"state": s.state(), "tunIfIndex": ifIndex,
			"rxBytes": rx, "txBytes": tx,
		})
	case "engine.diagnostics":
		payload := map[string]any{
			"service": ServiceName, "version": "dev", "state": s.state(),
			"provisioned": s.provisioned(),
		}
		if s.engine != nil {
			st := s.engine.Status()
			payload["category"] = st.Category
			payload["tunIfIndex"] = st.TunIfIndex
			payload["enginePid"] = st.EnginePID
			payload["engineVersion"] = st.EngineVer
			payload["restarts"] = st.Restarts
		}
		return ok(e.ID, e.Type, sess, payload)
	default:
		return fail(e.ID, e.Type, sess, "IPC_UNKNOWN_TYPE")
	}
}

func (s *Server) provisionStatusPayload(st provision.Status) map[string]any {
	b, _ := json.Marshal(st)
	var m map[string]any
	_ = json.Unmarshal(b, &m)
	m["state"] = s.state()
	if s.binaries != nil {
		for k, v := range s.binaries() {
			m[k] = v
		}
	}
	return m
}

func categoryOf(err error) string {
	if c := engine.CategoryOf(err); c != "" {
		return c
	}
	return "ENGINE_START_FAILED"
}

func statusPayload(st engine.Status) map[string]any {
	return map[string]any{
		"state": st.State, "category": st.Category, "source": st.Source,
		"grantId":  st.GrantID,
		"endpoint": st.Endpoint, "tunIfIndex": st.TunIfIndex,
		"enginePid": st.EnginePID, "engineVersion": st.EngineVer,
		"restarts": st.Restarts, "connectedAt": st.ConnectedAt,
	}
}

func wipe(b []byte) {
	for i := range b {
		b[i] = 0
	}
}

// Disconnect voids uncommitted uploads (04 §2.3), wipes staged config
// bytes, and stops any live tunnel session: a killed/crashed client
// must restore pre-connection routing instead of stranding routes,
// DNS or the kill switch (recovery case: client killed). The IPC
// session dies with the connection; reconnecting requires a fresh
// hello and a fresh Challenge+Grant to connect again.
func (s *Server) Disconnect() {
	s.mu.Lock()
	for _, u := range s.uploads {
		wipe(u.buf)
	}
	for _, u := range s.staged {
		wipe(u.buf)
	}
	s.uploads = map[string]*upload{}
	s.staged = map[string]*upload{}
	s.helloed = false
	s.sessionID = ""
	eng := s.engine
	s.mu.Unlock()
	if eng != nil {
		_ = eng.Stop(context.Background(), "client-disconnect")
	}
}
