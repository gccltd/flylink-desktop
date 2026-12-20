// Package ipc is the formal Windows engine-helper half of IPC-01
// (04-ipc-contracts.md), adopted from the poc/engine-helper contract model
// after review and extended with server-issued sessions and honest engine
// state. It is platform-independent logic; the Named Pipe transport and
// Win32 identity collection live in cmd/flylink-engine (pipe_windows.go).
//
// Honest-state rule: the engine (Wintun session) is not wired into this
// helper yet, so engine.start can never report CONNECTED here. Without a
// Connection Grant it is GRANT_INVALID; with one it is ENGINE_NOT_READY
// until the engine lands. Status therefore reports DISCONNECTED, and the
// UI must relay exactly that.
package ipc

import (
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"strings"
	"sync"
	"time"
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
	"engine.subscribe": true, "engine.diagnostics": true,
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

type challenge struct {
	nonce     string
	expiresAt time.Time
	consumed  bool
}

// ChallengeTTL bounds how long an issued challenge stays usable; the
// backend Grant TTL (5 min) is the outer bound, this is the local one.
const ChallengeTTL = 2 * time.Minute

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
	// challenges holds issued grant challenges by id until consumed
	// or expired (BE-GRANT-01 M2: CSPRNG three IDs, one-time use).
	challenges map[string]*challenge
	seq       int
	// StartExecutions counts engine.start attempts that passed grant and
	// config checks; replay must never bump it. It stays 0 while the
	// engine is not wired (start is refused before execution).
	StartExecutions int
}

func NewServer(epoch uint64, ident Identity, servicePID int) *Server {
	return &Server{
		epoch: epoch, ident: ident, pid: servicePID,
		seen: map[string]Envelope{}, uploads: map[string]*upload{},
		staged: map[string]*upload{}, challenges: map[string]*challenge{},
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
			"service":   ServiceName,
			"pid":       s.pid,
			"supported": []int{SupportedV},
			"sessionId": s.sessionID,
			"state":     "DISCONNECTED",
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
	case "grant.challenge":
		// CSPRNG three IDs (session_id/challenge_id/challenge_nonce):
		// the nonce is 32 random bytes, never a sequence number, so
		// a captured challenge cannot be predicted or replayed after
		// expiry/consumption (audit: deterministic stub replaced).
		idBytes := make([]byte, 16)
		nonceBytes := make([]byte, 32)
		if _, err := rand.Read(idBytes); err != nil {
			return fail(e.ID, e.Type, sess, "CHALLENGE_UNAVAILABLE")
		}
		if _, err := rand.Read(nonceBytes); err != nil {
			return fail(e.ID, e.Type, sess, "CHALLENGE_UNAVAILABLE")
		}
		challengeID := "ch-" + base64.RawURLEncoding.EncodeToString(idBytes)
		nonce := base64.RawURLEncoding.EncodeToString(nonceBytes)
		expiresAt := time.Now().Add(ChallengeTTL)
		s.challenges[challengeID] = &challenge{nonce: nonce, expiresAt: expiresAt}
		return ok(e.ID, e.Type, sess, map[string]any{
			"session_id":      sess,
			"challenge_id":    challengeID,
			"challenge_nonce": nonce,
			"expires_at_ms":   expiresAt.UnixMilli(),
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
		delete(s.staged, p.StagingID)
		return ok(e.ID, e.Type, sess, map[string]any{})
	case "engine.start":
		var p struct {
			StagedConfigRef string `json:"stagedConfigRef"`
			Grant           string `json:"grant"`
			ChallengeID     string `json:"challenge_id"`
			ChallengeNonce  string `json:"challenge_nonce"`
		}
		_ = json.Unmarshal(e.Payload, &p)
		if p.Grant == "" { // production: grant mandatory (04 §2.2.4)
			return fail(e.ID, e.Type, sess, "GRANT_INVALID")
		}
		// One-time Challenge: when the client presents the challenge
		// it applied with, it must be ours, unexpired, unconsumed and
		// nonce-matching; presenting it consumes it either way so a
		// replayed start can never reuse it. Full Grant verification
		// (signature/epoch/config_hash) is the M3 nine-step check.
		if p.ChallengeID != "" {
			ch := s.challenges[p.ChallengeID]
			if ch == nil || ch.consumed || ch.nonce != p.ChallengeNonce {
				return fail(e.ID, e.Type, sess, "CHALLENGE_INVALID")
			}
			ch.consumed = true
			if time.Now().After(ch.expiresAt) {
				return fail(e.ID, e.Type, sess, "CHALLENGE_EXPIRED")
			}
		}
		u := s.staged[p.StagedConfigRef]
		if u == nil || u.ownerSID != s.ident.SID || u.consumed {
			return fail(e.ID, e.Type, sess, "CONFIG_INVALID")
		}
		// Engine (Wintun session) is not wired into this helper yet and
		// BE-GRANT-01 has no production issuer: refuse honestly instead
		// of reporting a simulated CONNECTED.
		return fail(e.ID, e.Type, sess, "ENGINE_NOT_READY")
	case "engine.stop":
		return ok(e.ID, e.Type, sess, map[string]any{"state": "DISCONNECTED"})
	case "engine.status":
		return ok(e.ID, e.Type, sess, map[string]any{"state": "DISCONNECTED"})
	case "engine.subscribe":
		return ok(e.ID, e.Type, sess, map[string]any{"state": "DISCONNECTED"})
	case "engine.diagnostics":
		return ok(e.ID, e.Type, sess, map[string]any{
			"service": ServiceName, "version": "dev", "state": "DISCONNECTED",
		})
	default:
		return fail(e.ID, e.Type, sess, "IPC_UNKNOWN_TYPE")
	}
}

// Disconnect voids uncommitted uploads (04 §2.3). The session dies with
// the connection; reconnecting requires a fresh hello.
func (s *Server) Disconnect() {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.uploads = map[string]*upload{}
	s.challenges = map[string]*challenge{}
	s.helloed = false
	s.sessionID = ""
}
