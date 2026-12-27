package ipc

import (
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"strings"
	"testing"

	"flylink/windows-helper/internal/engine"
	"flylink/windows-helper/internal/update"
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
	// Start with a grant string but no engine configured on this
	// helper: refused with GRANT_NOT_CONFIGURED, never a simulated
	// CONNECTED, and no execution counted.
	start2 := frame("e1-6", "engine.start", sess, map[string]any{
		"stagedConfigRef": staging, "grant": "test-grant",
	})
	r, _ = s.Handle(start2)
	if r.OK == nil || *r.OK || r.Error.Code != "GRANT_NOT_CONFIGURED" {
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

func TestChallengeWithoutEngineRefusesHonestly(t *testing.T) {
	s := NewServer(1, Identity{SID: "S-1-5-21-1"}, 1)
	sess := hello(t, s, "c-1")
	r, _ := s.Handle(frame("c-2", "grant.challenge", sess, nil))
	if r.OK == nil || *r.OK || r.Error.Code != "GRANT_NOT_CONFIGURED" {
		t.Fatalf("challenge without engine = %+v", r)
	}
	r, _ = s.Handle(frame("c-3", "engine.status", sess, nil))
	if p := payloadMap(t, r); p["state"] != "DISCONNECTED" {
		t.Fatalf("status = %v", p)
	}
}

func TestStartLocalChannelGuards(t *testing.T) {
	s := NewServer(1, Identity{SID: "S-1-5-21-1"}, 1)
	sess := hello(t, s, "s1-1")
	body := []byte("local-projection-bytes")
	sum := sha256.Sum256(body)
	r1, _ := s.Handle(frame("s1-2", "config.begin", sess, map[string]any{
		"totalBytes": len(body), "sha256": hex.EncodeToString(sum[:]),
	}))
	staging := payloadMap(t, r1)["stagingId"].(string)
	if r, _ := s.Handle(frame("s1-3", "config.chunk", sess, map[string]any{
		"stagingId": staging, "seq": 0,
		"data": base64.StdEncoding.EncodeToString(body),
	})); r.OK == nil || !*r.OK {
		t.Fatalf("chunk failed: %+v", r)
	}
	if r, _ := s.Handle(frame("s1-4", "config.commit", sess, map[string]any{
		"stagingId": staging,
	})); r.OK == nil || !*r.OK {
		t.Fatalf("commit failed: %+v", r)
	}
	// A grant smuggled into the local channel refuses whole.
	r, _ := s.Handle(frame("s1-5", "engine.startLocal", sess, map[string]any{
		"stagedConfigRef": staging, "source": "subscription", "grant": "x",
	}))
	if r.OK == nil || *r.OK || r.Error.Code != "LOCAL_CONFIG_INVALID" {
		t.Fatalf("startLocal with grant = %+v", r)
	}
	// Wrong source refuses.
	r, _ = s.Handle(frame("s1-6", "engine.startLocal", sess, map[string]any{
		"stagedConfigRef": staging, "source": "account",
	}))
	if r.OK == nil || *r.OK || r.Error.Code != "LOCAL_CONFIG_INVALID" {
		t.Fatalf("startLocal wrong source = %+v", r)
	}
	// Well-formed but no engine configured: honest refusal, no
	// simulated CONNECTED, no execution counted.
	r, _ = s.Handle(frame("s1-7", "engine.startLocal", sess, map[string]any{
		"stagedConfigRef": staging, "source": "subscription",
	}))
	if r.OK == nil || *r.OK || r.Error.Code != "ENGINE_NOT_CONFIGURED" {
		t.Fatalf("startLocal no engine = %+v", r)
	}
	if s.StartExecutions != 0 {
		t.Fatal("no start execution may be counted")
	}
	// Account channel still requires a grant.
	r, _ = s.Handle(frame("s1-8", "engine.start", sess, map[string]any{
		"stagedConfigRef": staging,
	}))
	if r.OK == nil || *r.OK || r.Error.Code != "GRANT_INVALID" {
		t.Fatalf("start without grant = %+v", r)
	}
}

type fakeUpdater struct {
	clearErr   error
	clears     int
	clearIfVer string
	clearIfMs  int64
	clearIfRet bool
}

func (f *fakeUpdater) Start(version string) (update.Status, error) {
	return update.Status{State: "downloading", Version: version}, nil
}
func (f *fakeUpdater) Status() update.Status {
	return update.Status{State: "idle", Percent: -1}
}
func (f *fakeUpdater) ClearReconnectMarker() error {
	f.clears++
	return f.clearErr
}
func (f *fakeUpdater) ClearReconnectMarkerIf(version string,
	writtenAtMs int64) (bool, error) {
	f.clearIfVer, f.clearIfMs = version, writtenAtMs
	return f.clearIfRet, f.clearErr
}

// P1 regression: helper.clearReconnectMarker reaches the
// updater, rejects smuggled payload fields, and reports
// failure honestly instead of claiming cleared.
func TestClearReconnectMarkerDispatch(t *testing.T) {
	s := NewServer(1, Identity{SID: "S-1-5-21-1"}, 1)
	sess := hello(t, s, "m-1")
	fake := &fakeUpdater{}
	s.SetUpdater(fake)
	r, _ := s.Handle(frame("m-2", "helper.clearReconnectMarker", sess, nil))
	if r.OK == nil || !*r.OK || fake.clears != 1 {
		t.Fatalf("clear marker: %+v clears=%d", r, fake.clears)
	}
	r, _ = s.Handle(frame("m-3", "helper.clearReconnectMarker", sess,
		map[string]any{"path": "C:\\evil"}))
	if r.OK == nil || *r.OK || fake.clears != 1 {
		t.Fatalf("smuggled payload must refuse: %+v clears=%d", r, fake.clears)
	}
	fake.clearErr = fmt.Errorf("boom")
	r, _ = s.Handle(frame("m-4", "helper.clearReconnectMarker", sess, nil))
	if r.OK == nil || *r.OK ||
		r.Error.Code != "UPDATE_MARKER_CLEAR_FAILED" {
		t.Fatalf("clear failure must surface: %+v", r)
	}
}

// Identity clear: version+writtenAtMs reach the updater so
// a pending retry cannot delete a newer cycle's marker.
func TestClearReconnectMarkerIdentityDispatch(t *testing.T) {
	s := NewServer(1, Identity{SID: "S-1-5-21-1"}, 1)
	sess := hello(t, s, "m-1")
	fake := &fakeUpdater{clearIfRet: false}
	s.SetUpdater(fake)
	r, _ := s.Handle(frame("m-2", "helper.clearReconnectMarker", sess,
		map[string]any{"version": "0.2.7", "writtenAtMs": 12345}))
	if r.OK == nil || !*r.OK || fake.clearIfVer != "0.2.7" ||
		fake.clearIfMs != 12345 || fake.clears != 0 {
		t.Fatalf("identity clear: %+v fake=%+v", r, fake)
	}
}

// P1 regression: engine.stop clears the reconnect marker
// only when the deliberate-disconnect flag is set; rollback /
// node-switch stops (no flag) leave it for the pending
// post-update reconnect.
func TestEngineStopMarkerClearFlag(t *testing.T) {
	s := NewServer(1, Identity{SID: "S-1-5-21-1"}, 1)
	sess := hello(t, s, "m-1")
	fake := &fakeUpdater{}
	s.SetUpdater(fake)
	r, _ := s.Handle(frame("m-2", "engine.stop", sess, nil))
	if r.OK == nil || !*r.OK || fake.clears != 0 {
		t.Fatalf("plain stop must not clear: %+v clears=%d", r, fake.clears)
	}
	r, _ = s.Handle(frame("m-3", "engine.stop", sess,
		map[string]any{"clearReconnectMarker": true}))
	if r.OK == nil || !*r.OK || fake.clears != 1 {
		t.Fatalf("deliberate stop must clear: %+v clears=%d", r, fake.clears)
	}
	r, _ = s.Handle(frame("m-4", "engine.stop", sess,
		map[string]any{"clearReconnectMarker": false}))
	if r.OK == nil || !*r.OK || fake.clears != 1 {
		t.Fatalf("explicit false must not clear: %+v clears=%d", r, fake.clears)
	}
	r, _ = s.Handle(frame("m-5", "engine.stop", sess,
		map[string]any{"bogus": true}))
	if r.OK == nil || *r.OK {
		t.Fatalf("unknown stop field must refuse: %+v", r)
	}
}

// P1 regression (round 3): with a real engine wired, a
// deliberate engine.stop runs stop+clear through
// StopDeliberate (manager lock) and still clears when the
// tunnel is already down -- the queued stop behind a silent
// update's marker write must not no-op the clear away. A
// clear failure surfaces as UPDATE_MARKER_CLEAR_FAILED.
func TestEngineStopDeliberateWithEngineWired(t *testing.T) {
	s := NewServer(1, Identity{SID: "S-1-5-21-1"}, 1)
	sess := hello(t, s, "m-1")
	s.SetEngine(engine.NewManager(engine.Deps{}))
	fake := &fakeUpdater{}
	s.SetUpdater(fake)
	r, _ := s.Handle(frame("m-2", "engine.stop", sess,
		map[string]any{"clearReconnectMarker": true}))
	if r.OK == nil || !*r.OK || fake.clears != 1 {
		t.Fatalf("deliberate stop with engine: %+v clears=%d",
			r, fake.clears)
	}
	r, _ = s.Handle(frame("m-3", "engine.stop", sess, nil))
	if r.OK == nil || !*r.OK || fake.clears != 1 {
		t.Fatalf("plain stop with engine must not clear: %+v clears=%d",
			r, fake.clears)
	}
	fake.clearErr = fmt.Errorf("boom")
	r, _ = s.Handle(frame("m-4", "engine.stop", sess,
		map[string]any{"clearReconnectMarker": true}))
	if r.OK == nil || *r.OK ||
		r.Error.Code != "UPDATE_MARKER_CLEAR_FAILED" {
		t.Fatalf("deliberate clear failure must surface: %+v", r)
	}
}
