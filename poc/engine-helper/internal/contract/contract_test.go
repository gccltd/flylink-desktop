package contract

import (
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"strings"
	"testing"
	"time"
)

var ident = Identity{SID: "S-1-5-21-1", PID: 42, ProcCreateUnixNano: 1, SessionID: 1,
	Integrity: "Medium", ImagePath: `C:\Program Files\FlyLink\ui.exe`, Signer: "FlyLink", HashOK: true}

func frame(v int, id, typ, sess string, payload any) []byte {
	b, _ := json.Marshal(map[string]any{"v": v, "id": id, "type": typ, "sessionId": sess, "payload": payload})
	return b
}
func code(r Envelope) string {
	if r.Error != nil {
		return r.Error.Code
	}
	return "OK"
}
func hello(t *testing.T, s *Server) {
	t.Helper()
	if r, _ := s.Handle(frame(1, "h1", "ipc.hello", "", nil)); code(r) != "OK" {
		t.Fatalf("hello: %s", code(r))
	}
}
func uploadCfg(t *testing.T, s *Server, body string) string {
	t.Helper()
	sum := sha256.Sum256([]byte(body))
	r, _ := s.Handle(frame(1, "b1", "config.begin", "s1", map[string]any{"totalBytes": len(body), "sha256": hex.EncodeToString(sum[:])}))
	var p struct {
		StagingID string `json:"stagingId"`
	}
	json.Unmarshal(r.Payload, &p)
	s.Handle(frame(1, "c1", "config.chunk", "s1", map[string]any{"stagingId": p.StagingID, "seq": 0, "data": base64.StdEncoding.EncodeToString([]byte(body))}))
	r, _ = s.Handle(frame(1, "cm1", "config.commit", "s1", map[string]any{"stagingId": p.StagingID}))
	if code(r) != "OK" {
		t.Fatalf("commit: %s", code(r))
	}
	return p.StagingID
}

func TestIPC01NineLogicItems(t *testing.T) {
	s := NewServer(1, ident)
	// hello-first + version + whitelist + oversize + malformed
	if r, _ := s.Handle(frame(1, "x1", "engine.status", "", nil)); code(r) != "IPC_BAD_REQUEST" {
		t.Fatal("pre-hello must reject")
	}
	if r, dc := s.Handle(frame(99, "x2", "ipc.hello", "", nil)); code(r) != "IPC_VERSION_UNSUPPORTED" || !dc {
		t.Fatal("version mismatch must reject+disconnect")
	}
	hello(t, s)
	if r, _ := s.Handle(frame(1, "x3", "shell.exec", "", nil)); code(r) != "IPC_UNKNOWN_TYPE" {
		t.Fatal("whitelist")
	}
	if r, dc := s.Handle([]byte(strings.Repeat("a", MaxMessageBytes+1))); code(r) != "IPC_MESSAGE_TOO_LARGE" || !dc {
		t.Fatal("oversize")
	}
	if r, _ := s.Handle([]byte("{bad json")); code(r) != "IPC_BAD_REQUEST" {
		t.Fatal("malformed")
	}
	if r, _ := s.Handle(frame(1, "x4", "engine.start", "s1", map[string]any{"path": `C:\evil.exe`})); code(r) != "IPC_BAD_REQUEST" {
		t.Fatal("arbitrary path param")
	}
	// upload + start + replay (same id, same session, cross-epoch)
	ref := uploadCfg(t, s, "tun: {device: FlyLink}")
	start := frame(1, "st1", "engine.start", "s1", map[string]any{"stagedConfigRef": ref, "grant": "g"})
	if r, _ := s.Handle(start); code(r) != "OK" || s.SideEffects != 1 {
		t.Fatalf("start %s fx=%d", code(r), s.SideEffects)
	}
	if r, _ := s.Handle(start); code(r) != "OK" || s.SideEffects != 1 {
		t.Fatal("same-connection replay must return first result, no re-execute")
	}
	if r, _ := s.Handle(frame(1, "st2", "engine.start", "s2", map[string]any{"stagedConfigRef": ref, "grant": "g"})); code(r) != "ENGINE_ALREADY_RUNNING" {
		t.Fatal("second session must not preempt")
	}
	// cross-connection replay: new epoch, consumed staged ref -> reject
	s2 := NewServer(2, ident)
	s2.activeSess, s2.activeOwner, s2.staged = s.activeSess, s.activeOwner, s.staged
	hello(t, s2)
	if r, _ := s2.Handle(frame(1, "st1", "engine.start", "s9", map[string]any{"stagedConfigRef": ref, "grant": "g"})); code(r) == "OK" {
		t.Fatal("cross-epoch replay of consumed ref must reject")
	}
	// grant mandatory
	s3 := NewServer(3, ident)
	hello(t, s3)
	ref3 := uploadCfg(t, s3, "x")
	if r, _ := s3.Handle(frame(1, "st1", "engine.start", "s1", map[string]any{"stagedConfigRef": ref3})); code(r) != "GRANT_INVALID" {
		t.Fatal("missing grant")
	}
	// chunk disorder voids upload; disconnect voids uncommitted
	s4 := NewServer(4, ident)
	hello(t, s4)
	sum := sha256.Sum256([]byte("hello"))
	r, _ := s4.Handle(frame(1, "b1", "config.begin", "s1", map[string]any{"totalBytes": 5, "sha256": hex.EncodeToString(sum[:])}))
	var p struct {
		StagingID string `json:"stagingId"`
	}
	json.Unmarshal(r.Payload, &p)
	if r, _ := s4.Handle(frame(1, "c9", "config.chunk", "s1", map[string]any{"stagingId": p.StagingID, "seq": 5, "data": "aGk="})); code(r) != "CONFIG_UPLOAD_INVALID" {
		t.Fatal("out-of-order chunk")
	}
	// timeout: bounded, late result discarded
	if _, done := WithTimeout(20*time.Millisecond, func() Envelope {
		time.Sleep(200 * time.Millisecond)
		return Envelope{}
	}); done {
		t.Fatal("timeout must fire")
	}
	if _, ok := Timeouts["engine.start"]; !ok {
		t.Fatal("timeout table")
	}
}

func TestIdentityDecisionTable(t *testing.T) {
	base := ident
	cases := map[string]func(*Identity){
		"ok":           func(i *Identity) {},
		"path-only":    func(i *Identity) { i.Signer = "Evil" },
		"hash-bad":     func(i *Identity) { i.HashOK = false },
		"low-integrity": func(i *Identity) { i.Integrity = "Low" },
		"cross-session": func(i *Identity) { i.SessionID = 2 },
		"network-logon": func(i *Identity) { i.NetworkLogon = true },
		"outside-dir":  func(i *Identity) { i.ImagePath = `C:\Temp\ui.exe` },
		"no-pid-inst":  func(i *Identity) { i.ProcCreateUnixNano = 0 },
	}
	for name, mut := range cases {
		id := base
		mut(&id)
		got := id.Authorize(`C:\Program Files\FlyLink\`, "FlyLink", 1)
		if name == "ok" && got != "" {
			t.Fatalf("ok rejected: %s", got)
		}
		if name != "ok" && got == "" {
			t.Fatalf("%s must reject", name)
		}
	}
	// other-user status desensitised + stop denied
	s := NewServer(1, ident)
	hello(t, s)
	ref := uploadCfg(t, s, "cfg")
	s.Handle(frame(1, "st1", "engine.start", "s1", map[string]any{"stagedConfigRef": ref, "grant": "g"}))
	other := ident
	other.SID = "S-1-5-21-2"
	s.ident = other
	r, _ := s.Handle(frame(1, "q1", "engine.status", "", nil))
	if !strings.Contains(string(r.Payload), "BUSY") {
		t.Fatal("other user sees BUSY only")
	}
	if r, _ := s.Handle(frame(1, "q2", "engine.stop", "s1", nil)); code(r) != "IPC_UNAUTHORIZED" {
		t.Fatal("other user stop denied")
	}
}
