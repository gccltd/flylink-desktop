// Package contract is a language-agnostic model of 04-ipc-contracts.md
// IPC-01 semantics. It proves envelope/whitelist/dedup/replay/upload logic
// only; it does NOT prove Named Pipes, ACL, SID or Authenticode behaviour.
package contract

import (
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
)

var Whitelist = map[string]bool{
	"ipc.hello": true, "config.begin": true, "config.chunk": true,
	"config.commit": true, "config.abort": true, "grant.challenge": true,
	"engine.start": true, "engine.stop": true, "engine.status": true,
	"engine.subscribe": true, "engine.diagnostics": true,
}

// Timeout design values from 04 §2.4 (VERIFY, POC-calibrated on Windows).
var Timeouts = map[string]time.Duration{
	"ipc.hello": 5 * time.Second, "engine.status": 5 * time.Second,
	"engine.subscribe": 5 * time.Second, "config.begin": 10 * time.Second,
	"config.commit": 10 * time.Second, "config.abort": 10 * time.Second,
	"engine.start": 60 * time.Second, "engine.stop": 60 * time.Second,
	"engine.diagnostics": 10 * time.Second,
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
	return Envelope{V: SupportedV, ID: id, Type: typ + ".result", SessionID: sess, OK: &t, Payload: b}
}

// Identity is what the Windows layer must supply (SID/session/integrity/
// signature). Here it is injected; deciding on it is pure logic.
type Identity struct {
	SID, ImagePath, Signer string
	PID                    int
	ProcCreateUnixNano     int64
	SessionID              int
	Integrity              string // Low|Medium|High|System
	NetworkLogon           bool
	HashOK                 bool
}

func (i Identity) Authorize(installDir, wantSigner string, wantSession int) string {
	switch {
	case i.SID == "" || i.PID <= 0 || i.ProcCreateUnixNano == 0:
		return "IPC_UNAUTHORIZED"
	case i.NetworkLogon:
		return "IPC_UNAUTHORIZED"
	case i.SessionID != wantSession:
		return "IPC_UNAUTHORIZED"
	case i.Integrity == "Low" || i.Integrity == "":
		return "IPC_UNAUTHORIZED"
	case !strings.HasPrefix(strings.ToLower(i.ImagePath), strings.ToLower(installDir)):
		return "IPC_UNAUTHORIZED"
	case i.Signer != wantSigner || !i.HashOK: // path alone never suffices
		return "IPC_UNAUTHORIZED"
	}
	return ""
}

type upload struct {
	ownerSID, session string
	total             int
	sha               string
	buf               []byte
	nextSeq           int
	committed         bool
	consumed          bool
}

type Server struct {
	mu          sync.Mutex
	epoch       uint64 // connection epoch; new connection => new epoch
	seen        map[string]Envelope
	helloed     bool
	ident       Identity
	uploads     map[string]*upload
	staged      map[string]*upload
	activeSess  string
	activeOwner string
	SideEffects int // counts real start executions; replay must not bump it
	seq         int
}

func NewServer(epoch uint64, id Identity) *Server {
	return &Server{epoch: epoch, seen: map[string]Envelope{}, ident: id,
		uploads: map[string]*upload{}, staged: map[string]*upload{}}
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
	// (epoch,id) dedup: replay inside a connection returns first result,
	// never re-executes side effects.
	key := fmt.Sprintf("%d/%s", s.epoch, e.ID)
	if prev, dup := s.seen[key]; dup {
		return prev, false
	}
	resp := s.dispatch(e)
	s.seen[key] = resp
	return resp, false
}

func (s *Server) dispatch(e Envelope) Envelope {
	if e.Type != "ipc.hello" && !s.helloed {
		return fail(e.ID, e.Type, e.SessionID, "IPC_BAD_REQUEST")
	}
	// Reject arbitrary path/command/url parameters anywhere in payload.
	low := strings.ToLower(string(e.Payload))
	for _, bad := range []string{`"path"`, `"command"`, `"cmd"`, `"url"`, `"executable"`, `"shell"`} {
		if strings.Contains(low, bad) {
			return fail(e.ID, e.Type, e.SessionID, "IPC_BAD_REQUEST")
		}
	}
	switch e.Type {
	case "ipc.hello":
		s.helloed = true
		return ok(e.ID, e.Type, e.SessionID, map[string]any{"v": SupportedV, "supported": []int{1}})
	case "grant.challenge":
		s.seq++
		return ok(e.ID, e.Type, e.SessionID, map[string]any{
			"session_id": fmt.Sprintf("sess-%d-%d", s.epoch, s.seq),
			"challenge_id": fmt.Sprintf("ch-%d-%d", s.epoch, s.seq),
			"challenge_nonce": fmt.Sprintf("nonce-%d-%d", s.epoch, s.seq)})
	case "config.begin":
		var p struct {
			TotalBytes int    `json:"totalBytes"`
			SHA256     string `json:"sha256"`
		}
		if json.Unmarshal(e.Payload, &p) != nil || p.TotalBytes <= 0 || p.TotalBytes > MaxConfigBytes || len(p.SHA256) != 64 {
			return fail(e.ID, e.Type, e.SessionID, "CONFIG_UPLOAD_INVALID")
		}
		s.seq++
		id := fmt.Sprintf("stg-%d-%d", s.epoch, s.seq)
		s.uploads[id] = &upload{ownerSID: s.ident.SID, session: e.SessionID, total: p.TotalBytes, sha: p.SHA256}
		return ok(e.ID, e.Type, e.SessionID, map[string]any{"stagingId": id, "maxChunk": MaxChunkBytes})
	case "config.chunk":
		var p struct {
			StagingID string `json:"stagingId"`
			Seq       int    `json:"seq"`
			Data      string `json:"data"`
		}
		json.Unmarshal(e.Payload, &p)
		u := s.uploads[p.StagingID]
		data, err := base64.StdEncoding.DecodeString(p.Data)
		if u == nil || u.ownerSID != s.ident.SID || err != nil || p.Seq != u.nextSeq ||
			len(data) > MaxChunkBytes || len(u.buf)+len(data) > u.total {
			delete(s.uploads, p.StagingID) // disorder voids whole upload
			return fail(e.ID, e.Type, e.SessionID, "CONFIG_UPLOAD_INVALID")
		}
		u.buf = append(u.buf, data...)
		u.nextSeq++
		return ok(e.ID, e.Type, e.SessionID, map[string]any{"seq": p.Seq})
	case "config.commit":
		var p struct {
			StagingID string `json:"stagingId"`
		}
		json.Unmarshal(e.Payload, &p)
		u := s.uploads[p.StagingID]
		if u == nil || u.ownerSID != s.ident.SID {
			return fail(e.ID, e.Type, e.SessionID, "CONFIG_UPLOAD_INVALID")
		}
		sum := sha256.Sum256(u.buf)
		if len(u.buf) != u.total || hex.EncodeToString(sum[:]) != strings.ToLower(u.sha) {
			delete(s.uploads, p.StagingID)
			return fail(e.ID, e.Type, e.SessionID, "CONFIG_DIGEST_MISMATCH")
		}
		u.committed = true
		s.staged[p.StagingID] = u
		delete(s.uploads, p.StagingID)
		return ok(e.ID, e.Type, e.SessionID, map[string]any{"stagedConfigRef": p.StagingID})
	case "config.abort":
		var p struct {
			StagingID string `json:"stagingId"`
		}
		json.Unmarshal(e.Payload, &p)
		delete(s.uploads, p.StagingID)
		return ok(e.ID, e.Type, e.SessionID, map[string]any{})
	case "engine.start":
		var p struct {
			StagedConfigRef string `json:"stagedConfigRef"`
			Grant           string `json:"grant"`
		}
		json.Unmarshal(e.Payload, &p)
		if e.SessionID == "" {
			return fail(e.ID, e.Type, e.SessionID, "IPC_BAD_REQUEST")
		}
		if s.activeSess == e.SessionID { // idempotent same-session resend
			return ok(e.ID, e.Type, e.SessionID, map[string]any{"state": "CONNECTED", "idempotent": true})
		}
		if s.activeSess != "" {
			return fail(e.ID, e.Type, e.SessionID, "ENGINE_ALREADY_RUNNING")
		}
		u := s.staged[p.StagedConfigRef]
		if u == nil || u.ownerSID != s.ident.SID || u.consumed {
			return fail(e.ID, e.Type, e.SessionID, "CONFIG_INVALID")
		}
		if p.Grant == "" { // production: grant mandatory (04 §2.2.4)
			return fail(e.ID, e.Type, e.SessionID, "GRANT_INVALID")
		}
		u.consumed = true
		s.activeSess, s.activeOwner = e.SessionID, s.ident.SID
		s.SideEffects++
		return ok(e.ID, e.Type, e.SessionID, map[string]any{"state": "CONNECTED"})
	case "engine.stop":
		if s.activeSess != "" && s.activeOwner != s.ident.SID {
			return fail(e.ID, e.Type, e.SessionID, "IPC_UNAUTHORIZED")
		}
		s.activeSess, s.activeOwner = "", ""
		return ok(e.ID, e.Type, e.SessionID, map[string]any{"state": "DISCONNECTED"})
	case "engine.status":
		st := "DISCONNECTED"
		if s.activeSess != "" {
			st = "CONNECTED"
			if s.activeOwner != s.ident.SID {
				st = "BUSY" // desensitised for other users
			}
		}
		return ok(e.ID, e.Type, e.SessionID, map[string]any{"state": st})
	default:
		return ok(e.ID, e.Type, e.SessionID, map[string]any{})
	}
}

// Disconnect voids uncommitted uploads (04 §2.3); session survives UI loss.
func (s *Server) Disconnect() {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.uploads = map[string]*upload{}
	s.helloed = false
}

// WithTimeout models bounded wait: late response is discarded, not applied
// to a later session.
func WithTimeout(d time.Duration, fn func() Envelope) (Envelope, bool) {
	ch := make(chan Envelope, 1)
	go func() { ch <- fn() }()
	select {
	case r := <-ch:
		return r, true
	case <-time.After(d):
		return fail("", "ipc", "", "IPC_TIMEOUT"), false
	}
}
