package ipc

import (
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"strings"
	"testing"
)

func frame(id, typ, sess string, payload any) []byte {
	m := map[string]any{"v": 1, "id": id, "type": typ, "ts": 0}
	if sess != "" {
		m["sessionId"] = sess
	}
	if payload != nil {
		m["payload"] = payload
	}
	b, _ := json.Marshal(m)
	return b
}

func payloadMap(t *testing.T, e Envelope) map[string]any {
	t.Helper()
	var m map[string]any
	if err := json.Unmarshal(e.Payload, &m); err != nil {
		t.Fatalf("payload not object: %v", err)
	}
	return m
}

func hello(t *testing.T, s *Server, id string) string {
	t.Helper()
	resp, disc := s.Handle(frame(id, "ipc.hello", "", map[string]any{"client": "test"}))
	if disc || resp.OK == nil || !*resp.OK {
		t.Fatalf("hello failed: %+v disc=%v", resp, disc)
	}
	p := payloadMap(t, resp)
	if p["service"] != ServiceName {
		t.Fatalf("hello identity = %v", p["service"])
	}
	sess, _ := p["sessionId"].(string)
	if sess == "" || sess != resp.SessionID {
		t.Fatalf("hello session mismatch: %q vs %q", sess, resp.SessionID)
	}
	if p["state"] != "DISCONNECTED" {
		t.Fatalf("hello must report honest DISCONNECTED, got %v", p["state"])
	}
	return sess
}

func TestItem1HelloStatusHonestDisconnected(t *testing.T) {
	s := NewServer(1, Identity{SID: "S-1-5-21-1"}, 1234)
	sess := hello(t, s, "e1-1")
	resp, _ := s.Handle(frame("e1-2", "engine.status", sess, nil))
	if p := payloadMap(t, resp); p["state"] != "DISCONNECTED" {
		t.Fatalf("status = %v", p["state"])
	}
	// Pre-hello frames are refused.
	s2 := NewServer(2, Identity{SID: "S-1-5-21-1"}, 1234)
	resp, _ = s2.Handle(frame("x", "engine.status", "", nil))
	if resp.OK == nil || *resp.OK {
		t.Fatal("pre-hello status must be refused")
	}
}

func TestItem2AuthorizeMatrix(t *testing.T) {
	good := Identity{
		SID: "S-1-5-21-1001", PID: 42, ProcCreateUnixNano: 1,
		SessionID: 1, Integrity: "Medium",
		ImagePath: `C:\Program Files\FlyLink\FlyLink.exe`,
		Signer:    "FlyLink", HashOK: true,
	}
	if code := good.Authorize(`C:\Program Files\FlyLink`, "FlyLink", good.SID, 1); code != "" {
		t.Fatalf("good identity rejected: %s", code)
	}
	bads := []Identity{
		{}, // nothing known
		func() Identity { i := good; i.SID = "S-1-5-21-9999"; return i }(),
		func() Identity { i := good; i.NetworkLogon = true; return i }(),
		func() Identity { i := good; i.SessionID = 2; return i }(),
		func() Identity { i := good; i.Integrity = "Low"; return i }(),
		func() Identity { i := good; i.ImagePath = `C:\Users\evil\FlyLink.exe`; return i }(),
		func() Identity { i := good; i.Signer = "Evil"; return i }(),
		func() Identity { i := good; i.HashOK = false; return i }(),
	}
	for n, bad := range bads {
		if code := bad.Authorize(`C:\Program Files\FlyLink`, "FlyLink", good.SID, 1); code == "" {
			t.Fatalf("bad identity %d accepted", n)
		}
	}
}

func TestItem3PipeSDDL(t *testing.T) {
	sid := "S-1-5-21-3745338960-2466906661-3909743245-500"
	sddl := PipeSDDL(sid)
	if err := ValidateSDDL(sddl, sid); err != nil {
		t.Fatal(err)
	}
	for _, bad := range []string{"S-1-1-0", "x)(A;;GA;;;WD", "", "S-1-5-21-"} {
		// Note: S-1-1-0 is a syntactically valid SID (Everyone); the DACL
		// builder must still not be fed it as the "user" in production —
		// ValidateSDDL only checks syntax/shape, transport picks the SID.
		if bad != "S-1-1-0" && ValidSID(bad) {
			t.Fatalf("ValidSID accepted %q", bad)
		}
	}
	if err := ValidateSDDL("D:P(A;;GA;;;WD)", sid); err == nil {
		t.Fatal("Everyone grant must be rejected")
	}
}

func TestItem4And9DedupReplayNoSideEffects(t *testing.T) {
	s := NewServer(1, Identity{SID: "S-1-5-21-1"}, 1)
	sess := hello(t, s, "e1-1")
	body := []byte("config-bytes")
	sum := sha256.Sum256(body)
	begin := frame("e1-2", "config.begin", sess, map[string]any{
		"totalBytes": len(body), "sha256": hex.EncodeToString(sum[:]),
	})
	r1, _ := s.Handle(begin)
	r2, _ := s.Handle(begin) // exact replay, same id
	if string(r1.Payload) != string(r2.Payload) {
		t.Fatal("dedup must return the first result")
	}
	staging := payloadMap(t, r1)["stagingId"].(string)
	chunk := frame("e1-3", "config.chunk", sess, map[string]any{
		"stagingId": staging, "seq": 0,
		"data": base64.StdEncoding.EncodeToString(body),
	})
	if r, _ := s.Handle(chunk); r.OK == nil || !*r.OK {
		t.Fatalf("chunk failed: %+v", r)
	}
	commit := frame("e1-4", "config.commit", sess, map[string]any{"stagingId": staging})
	if r, _ := s.Handle(commit); r.OK == nil || !*r.OK {
		t.Fatalf("commit failed: %+v", r)
	}
	// Start without grant: refused, state stays DISCONNECTED.
	start := frame("e1-5", "engine.start", sess, map[string]any{
		"stagedConfigRef": staging,
	})
	r, _ := s.Handle(start)
	if r.OK == nil || *r.OK || r.Error.Code != "GRANT_INVALID" {
		t.Fatalf("start without grant = %+v", r)
	}
	// Start with a grant string: still refused (engine not wired), never
	// a simulated CONNECTED, and no execution counted.
	start2 := frame("e1-6", "engine.start", sess, map[string]any{
		"stagedConfigRef": staging, "grant": "test-grant",
	})
	r, _ = s.Handle(start2)
	if r.OK == nil || *r.OK || r.Error.Code != "ENGINE_NOT_READY" {
		t.Fatalf("start with grant = %+v", r)
	}
	if s.StartExecutions != 0 {
		t.Fatal("no start execution may be counted")
	}
	r, _ = s.Handle(frame("e1-7", "engine.status", sess, nil))
	if p := payloadMap(t, r); p["state"] != "DISCONNECTED" {
		t.Fatalf("state after refused starts = %v", p["state"])
	}
}

func TestItem6ReconnectSessionRotationKillsCapturedFrames(t *testing.T) {
	ident := Identity{SID: "S-1-5-21-1"}
	s1 := NewServer(1, ident, 1)
	sess1 := hello(t, s1, "e1-1")
	captured := frame("e1-2", "engine.status", sess1, nil)
	s1.Disconnect()

	s2 := NewServer(2, ident, 1)
	sess2 := hello(t, s2, "e2-1")
	if sess1 == sess2 {
		t.Fatal("session must rotate across reconnect")
	}
	r, _ := s2.Handle(captured) // replayed frame from previous connection
	if r.OK == nil || *r.OK || r.Error.Code != "IPC_UNAUTHORIZED" {
		t.Fatalf("captured frame after reconnect = %+v", r)
	}
}

func TestItem7VersionAndItem8IllegalCommands(t *testing.T) {
	s := NewServer(1, Identity{SID: "S-1-5-21-1"}, 1)
	sess := hello(t, s, "e1-1")

	badV, _ := json.Marshal(map[string]any{"v": 2, "id": "v2", "type": "engine.status", "sessionId": sess})
	r, disc := s.Handle(badV)
	if !disc || r.Error == nil || r.Error.Code != "IPC_VERSION_UNSUPPORTED" {
		t.Fatalf("v2 frame = %+v disc=%v", r, disc)
	}
	r, _ = s.Handle(frame("i1", "shell.exec", sess, nil))
	if r.Error == nil || r.Error.Code != "IPC_UNKNOWN_TYPE" {
		t.Fatalf("unknown type = %+v", r)
	}
	for n, payload := range []map[string]any{
		{"path": `C:\evil.exe`},
		{"nested": map[string]any{"command": "calc"}},
		{"url": "https://example.invalid"},
	} {
		r, _ = s.Handle(frame(fmt.Sprintf("i%d", n+2), "engine.start", sess, payload))
		if r.Error == nil || r.Error.Code != "IPC_BAD_REQUEST" {
			t.Fatalf("forbidden payload %v = %+v", payload, r)
		}
	}
	// Malformed + oversize.
	r, _ = s.Handle([]byte("not json"))
	if r.Error == nil || r.Error.Code != "IPC_BAD_REQUEST" {
		t.Fatalf("malformed = %+v", r)
	}
	r, disc = s.Handle([]byte(strings.Repeat("a", MaxMessageBytes+1)))
	if !disc || r.Error == nil || r.Error.Code != "IPC_MESSAGE_TOO_LARGE" {
		t.Fatalf("oversize = %+v disc=%v", r, disc)
	}
}

func TestConfigDigestMismatchAndDisorder(t *testing.T) {
	s := NewServer(1, Identity{SID: "S-1-5-21-1"}, 1)
	sess := hello(t, s, "e1-1")
	r, _ := s.Handle(frame("c1", "config.begin", sess, map[string]any{
		"totalBytes": 4, "sha256": strings.Repeat("0", 64),
	}))
	staging := payloadMap(t, r)["stagingId"].(string)
	// Out-of-order chunk voids the upload.
	r, _ = s.Handle(frame("c2", "config.chunk", sess, map[string]any{
		"stagingId": staging, "seq": 1,
		"data": base64.StdEncoding.EncodeToString([]byte("ab")),
	}))
	if r.Error == nil || r.Error.Code != "CONFIG_UPLOAD_INVALID" {
		t.Fatalf("disordered chunk = %+v", r)
	}
}

// BE-GRANT-01 M2: grant.challenge must be CSPRNG three IDs (32-byte
// nonce, session bound, expiry present), unique per issue, and a
// presented challenge is consumed exactly once by engine.start.
func TestGrantChallengeCsprngThreeIdsOneTime(t *testing.T) {
	s := NewServer(7, Identity{SID: "S-1-5-21-1"}, 1)
	sess := hello(t, s, "g1")
	r, _ := s.Handle(frame("g2", "grant.challenge", sess, nil))
	if r.OK == nil || !*r.OK {
		t.Fatalf("challenge failed: %+v", r)
	}
	p := payloadMap(t, r)
	if p["session_id"] != sess {
		t.Fatalf("challenge session_id = %v, want %v", p["session_id"], sess)
	}
	nonce, _ := p["challenge_nonce"].(string)
	raw, err := base64.RawURLEncoding.DecodeString(nonce)
	if err != nil || len(raw) != 32 {
		t.Fatalf("nonce must be 32 CSPRNG bytes, got %q err=%v", nonce, err)
	}
	challengeID, _ := p["challenge_id"].(string)
	if challengeID == "" || strings.HasPrefix(nonce, "nonce-") {
		t.Fatalf("deterministic challenge stub still present: %v", p)
	}
	if _, ok := p["expires_at_ms"].(float64); !ok {
		t.Fatalf("challenge missing expires_at_ms: %v", p)
	}
	// Second issue is a different challenge.
	r, _ = s.Handle(frame("g3", "grant.challenge", sess, nil))
	p2 := payloadMap(t, r)
	if p2["challenge_id"] == challengeID || p2["challenge_nonce"] == nonce {
		t.Fatal("challenges must be unique per issue")
	}
	// Stage a config, then present the first challenge to start:
	// engine is not wired (ENGINE_NOT_READY) but the challenge is
	// consumed, so replaying it is CHALLENGE_INVALID.
	body := []byte("config-bytes")
	sum := sha256.Sum256(body)
	r, _ = s.Handle(frame("g4", "config.begin", sess, map[string]any{
		"totalBytes": len(body), "sha256": hex.EncodeToString(sum[:]),
	}))
	staging := payloadMap(t, r)["stagingId"].(string)
	s.Handle(frame("g5", "config.chunk", sess, map[string]any{
		"stagingId": staging, "seq": 0,
		"data": base64.StdEncoding.EncodeToString(body),
	}))
	s.Handle(frame("g6", "config.commit", sess, map[string]any{
		"stagingId": staging,
	}))
	start := map[string]any{
		"stagedConfigRef": staging, "grant": "grant-text",
		"challenge_id": challengeID, "challenge_nonce": nonce,
	}
	r, _ = s.Handle(frame("g7", "engine.start", sess, start))
	if r.Error == nil || r.Error.Code != "ENGINE_NOT_READY" {
		t.Fatalf("first start = %+v, want ENGINE_NOT_READY", r)
	}
	r, _ = s.Handle(frame("g8", "engine.start", sess, start))
	if r.Error == nil || r.Error.Code != "CHALLENGE_INVALID" {
		t.Fatalf("replayed challenge = %+v, want CHALLENGE_INVALID", r)
	}
	// Wrong nonce is invalid too.
	r, _ = s.Handle(frame("g9", "engine.start", sess, map[string]any{
		"stagedConfigRef": staging, "grant": "grant-text",
		"challenge_id": p2["challenge_id"], "challenge_nonce": "bogus",
	}))
	if r.Error == nil || r.Error.Code != "CHALLENGE_INVALID" {
		t.Fatalf("wrong nonce = %+v, want CHALLENGE_INVALID", r)
	}
	// config.abort drops the staged copy as well as uploads.
	s.Handle(frame("g10", "config.abort", sess, map[string]any{
		"stagingId": staging,
	}))
	r, _ = s.Handle(frame("g11", "engine.start", sess, map[string]any{
		"stagedConfigRef": staging, "grant": "grant-text",
	}))
	if r.Error == nil || r.Error.Code != "CONFIG_INVALID" {
		t.Fatalf("start after abort = %+v, want CONFIG_INVALID", r)
	}
}
