package ipc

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
	"math/big"
	"net/netip"
	"path/filepath"
	"regexp"
	"testing"
	"time"

	"flylink/windows-helper/internal/engine"
	"flylink/windows-helper/internal/grant"
	"flylink/windows-helper/internal/nettx"
	"flylink/windows-helper/internal/provision"
)

// Isolated end-to-end (synthetic issuer/device/node, fake engine):
// unconfigured helper refuses challenge -> client provisions over IPC
// (helper fetches keys itself; here a fake fetcher stands in for the
// HTTPS origin) -> UUID challenge with expires_at_ms -> Grant minted
// for the staged projection verifies -> CONNECTED receipt ->
// reprovision while connected refused -> stop.

type e2eFetcher struct{ ks provision.KeySet }

func (f e2eFetcher) Fetch(ctx context.Context) (provision.KeySet, error) { return f.ks, nil }

type e2eProc struct{ waitCh chan error }

func (p *e2eProc) Start(ctx context.Context, config []byte) error { return nil }
func (p *e2eProc) Healthy(ctx context.Context) error              { return nil }
func (p *e2eProc) Wait() <-chan error                             { return p.waitCh }
func (p *e2eProc) Stop(ctx context.Context) error {
	select {
	case p.waitCh <- errors.New("killed"):
	default:
	}
	return nil
}
func (p *e2eProc) PID() int        { return 4242 }
func (p *e2eProc) Version() string { return "fake-1.0" }

type e2eTun struct{ ifIndex int }

func (t *e2eTun) Open(ctx context.Context, cfg engine.TunConfig) (int, error) {
	t.ifIndex = 42
	return 42, nil
}
func (t *e2eTun) Close() error { t.ifIndex = 0; return nil }
func (t *e2eTun) IfIndex() int { return t.ifIndex }

type e2eBackend struct{ routes int }

func (b *e2eBackend) AddRoute(ctx context.Context, r nettx.Route) error {
	b.routes++
	return nil
}
func (b *e2eBackend) DeleteRoute(ctx context.Context, r nettx.Route) error {
	b.routes--
	return nil
}
func (b *e2eBackend) SetDNS(ctx context.Context, ifIndex int, servers []netip.Addr, apply bool) ([]netip.Addr, error) {
	return []netip.Addr{netip.MustParseAddr("192.168.1.1")}, nil
}
func (b *e2eBackend) EnableKillSwitch(ctx context.Context, ks nettx.KillSwitch) error {
	return nil
}
func (b *e2eBackend) DisableKillSwitch(ctx context.Context) error { return nil }

type e2eJournal struct{ state *nettx.State }

func (j *e2eJournal) Save(s nettx.State) error { j.state = &s; return nil }
func (j *e2eJournal) Load() (nettx.State, bool, error) {
	if j.state == nil {
		return nettx.State{}, false, nil
	}
	return *j.state, true, nil
}
func (j *e2eJournal) Clear() error { j.state = nil; return nil }

func coordB64(v *big.Int) string {
	b := make([]byte, 32)
	v.FillBytes(b)
	return base64.RawURLEncoding.EncodeToString(b)
}

func signRaw(t *testing.T, priv *ecdsa.PrivateKey, payload []byte) string {
	t.Helper()
	digest := sha256.Sum256(payload)
	r, s, err := ecdsa.Sign(rand.Reader, priv, digest[:])
	if err != nil {
		t.Fatal(err)
	}
	half := new(big.Int).Rsh(elliptic.P256().Params().N, 1)
	if s.Cmp(half) > 0 {
		s = new(big.Int).Sub(elliptic.P256().Params().N, s)
	}
	sig := make([]byte, 64)
	r.FillBytes(sig[:32])
	s.FillBytes(sig[32:])
	return base64.RawURLEncoding.EncodeToString(sig)
}

var uuidShape = regexp.MustCompile(
	`^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$`)

func TestProvisionThenChallengeGrantStartE2E(t *testing.T) {
	now := time.Now()
	mk := func() *ecdsa.PrivateKey {
		k, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
		if err != nil {
			t.Fatal(err)
		}
		return k
	}
	issuer, device := mk(), mk()
	deviceID := "dev_11111111-2222-4333-8444-555555555555"
	dx, dy := coordB64(device.PublicKey.X), coordB64(device.PublicKey.Y)
	dsum := sha256.Sum256([]byte(dx + "." + dy))
	deviceKeyID := hex.EncodeToString(dsum[:])

	backend := &e2eBackend{}
	mgr := engine.NewManager(engine.Deps{
		Process: func() engine.Process { return &e2eProc{waitCh: make(chan error, 1)} },
		Tun:     func() engine.TunDevice { return &e2eTun{} },
		Backend: backend,
		Journal: &e2eJournal{},
		Discover: func(ctx context.Context, ep netip.Addr) (engine.Gateway, error) {
			return engine.Gateway{Addr: netip.MustParseAddr("192.168.1.1"), IfIndex: 7}, nil
		},
	})
	prov := &provision.Provisioner{
		Store: provision.Store{Path: filepath.Join(t.TempDir(), "provision.json")},
		Fetcher: e2eFetcher{ks: provision.KeySet{
			Issuer: grant.PinnedIssuer, Audience: grant.PinnedAudience,
			Keys: []provision.Key{{
				KeyID: "key-1", Kty: "EC", Crv: "P-256",
				X: coordB64(issuer.PublicKey.X), Y: coordB64(issuer.PublicKey.Y),
				NotBefore: now.Unix() - 3600, NotAfter: now.Unix() + 86400,
				Status: "active",
			}},
		}},
		OnApply: func(st provision.State) error {
			v, err := st.Verifier()
			if err != nil {
				return err
			}
			return mgr.Reconfigure(v)
		},
	}
	s := NewServer(1, Identity{SID: "S-1-5-21-1"}, 1234)
	s.SetEngine(mgr)
	s.SetProvisioner(prov)
	s.SetBinariesReporter(func() map[string]any {
		return map[string]any{"mihomoPresent": true, "wintunPresent": true}
	})
	sess := hello(t, s, "p-1")

	// Unconfigured: challenge refuses honestly (the old deadlock is
	// broken by provisioning first, below).
	r, _ := s.Handle(frame("p-2", "grant.challenge", sess, nil))
	if r.OK == nil || *r.OK || r.Error.Code != "GRANT_NOT_CONFIGURED" {
		t.Fatalf("challenge before provision = %+v", r)
	}
	r, _ = s.Handle(frame("p-3", "helper.provisionStatus", sess, nil))
	if p := payloadMap(t, r); p["provisioned"] != false {
		t.Fatalf("provisionStatus before = %v", p)
	}

	// Provision challenge + proof. Smuggled issuer field refuses.
	r, _ = s.Handle(frame("p-4", "helper.provisionChallenge", sess, nil))
	pc := payloadMap(t, r)
	req := provision.Request{
		DeviceID: deviceID, DeviceKeyID: deviceKeyID,
		DeviceX: dx, DeviceY: dy,
		ChallengeID:    pc["challengeId"].(string),
		ChallengeNonce: pc["challengeNonce"].(string),
		IssuedAtMs:     now.UnixMilli(),
	}
	req.ProofSignature = signRaw(t, device, provision.ProofPayload(req))
	smuggled := map[string]any{
		"deviceId": req.DeviceID, "deviceKeyId": req.DeviceKeyID,
		"devicePublicKeyX": dx, "devicePublicKeyY": dy,
		"challengeId": req.ChallengeID, "challengeNonce": req.ChallengeNonce,
		"issuedAtMs": req.IssuedAtMs, "proofSignature": req.ProofSignature,
		"issuer": "evil",
	}
	r, _ = s.Handle(frame("p-5", "helper.provision", sess, smuggled))
	if r.OK == nil || *r.OK || r.Error.Code != provision.CatInvalid {
		t.Fatalf("smuggled issuer provision = %+v", r)
	}
	// Path smuggling is refused by the generic IPC guard.
	r, _ = s.Handle(frame("p-5b", "helper.provision", sess,
		map[string]any{"path": `C:\evil\mihomo.exe`}))
	if r.Error == nil || r.Error.Code != "IPC_BAD_REQUEST" {
		t.Fatalf("path smuggling = %+v", r)
	}
	r, _ = s.Handle(frame("p-6", "helper.provision", sess, req))
	if r.OK == nil || !*r.OK {
		t.Fatalf("provision = %+v", r)
	}
	if p := payloadMap(t, r); p["provisioned"] != true ||
		p["deviceId"] != deviceID || p["mihomoPresent"] != true {
		t.Fatalf("provision status payload = %v", p)
	}

	// Challenge: UUID triple + expires_at_ms (never ch-/sess-).
	r, _ = s.Handle(frame("p-7", "grant.challenge", sess, nil))
	if r.OK == nil || !*r.OK {
		t.Fatalf("challenge = %+v", r)
	}
	ch := payloadMap(t, r)
	for _, k := range []string{"session_id", "challenge_id"} {
		if !uuidShape.MatchString(ch[k].(string)) {
			t.Fatalf("%s not UUID: %v", k, ch[k])
		}
	}
	if _, ok := ch["expires_at_ms"].(float64); !ok {
		t.Fatalf("challenge missing expires_at_ms: %v", ch)
	}
	if _, bad := ch["expires_at"]; bad {
		t.Fatalf("challenge must not carry expires_at: %v", ch)
	}

	// Stage a synthetic projection and mint a Grant bound to it.
	projection := []byte(`{"version":1,"endpoint":"203.0.113.7",` +
		`"dns":["1.1.1.1"],"tun":{"name":"FlyLinkTun","mode":"engine",` +
		`"address4":"172.19.0.1/30","mtu":1400},"killSwitch":false,` +
		`"engineConfig":"tun:\n  enable: true\n  device: FlyLinkTun\n  auto-route: false\n"}`)
	psum := sha256.Sum256(projection)
	begin := frame("p-8", "config.begin", sess, map[string]any{
		"totalBytes": len(projection), "sha256": hex.EncodeToString(psum[:]),
	})
	r, _ = s.Handle(begin)
	staging := payloadMap(t, r)["stagingId"].(string)
	r, _ = s.Handle(frame("p-9", "config.chunk", sess, map[string]any{
		"stagingId": staging, "seq": 0,
		"data": base64.StdEncoding.EncodeToString(projection),
	}))
	if r.OK == nil || !*r.OK {
		t.Fatalf("chunk = %+v", r)
	}
	r, _ = s.Handle(frame("p-10", "config.commit", sess,
		map[string]any{"stagingId": staging}))
	if r.OK == nil || !*r.OK {
		t.Fatalf("commit = %+v", r)
	}

	nowSec := time.Now().Unix()
	claims := map[string]any{
		"schema_version": "1", "signature_format": "jws-compact",
		"issuer": grant.PinnedIssuer, "subject": "acct-synthetic",
		"audience": grant.PinnedAudience, "grant_id": "grant-e2e-1",
		"session_id": ch["session_id"], "challenge_id": ch["challenge_id"],
		"device_id": deviceID, "device_key_id": deviceKeyID,
		"config_hash":    hex.EncodeToString(psum[:]),
		"config_version": grant.PinnedConfigVersion, "entitlement_version": 1,
		"issued_at": nowSec, "not_before": nowSec, "expires_at": nowSec + 300,
		"challenge_nonce":          ch["challenge_nonce"],
		"global_revocation_epoch":  1,
		"account_revocation_epoch": 1,
		"device_revocation_epoch":  1,
		"key_id":                   "key-1",
	}
	header, _ := json.Marshal(map[string]any{
		"alg": "ES256", "kid": "key-1", "typ": "FLGRANT",
	})
	payload, _ := json.Marshal(claims)
	signingInput := base64.RawURLEncoding.EncodeToString(header) + "." +
		base64.RawURLEncoding.EncodeToString(payload)
	token := signingInput + "." + signRaw(t, issuer, []byte(signingInput))

	r, _ = s.Handle(frame("p-11", "engine.start", sess, map[string]any{
		"stagedConfigRef": staging, "grant": token,
		"challenge_id": ch["challenge_id"], "challenge_nonce": ch["challenge_nonce"],
	}))
	if r.OK == nil || !*r.OK {
		t.Fatalf("engine.start = %+v", r)
	}
	if p := payloadMap(t, r); p["state"] != "CONNECTED" {
		t.Fatalf("start payload = %v", p)
	}

	// Reprovision while CONNECTED is refused (trust roots frozen).
	r, _ = s.Handle(frame("p-12", "helper.provisionChallenge", sess, nil))
	pc2 := payloadMap(t, r)
	req2 := req
	req2.ChallengeID = pc2["challengeId"].(string)
	req2.ChallengeNonce = pc2["challengeNonce"].(string)
	req2.IssuedAtMs = time.Now().UnixMilli()
	req2.ProofSignature = signRaw(t, device, provision.ProofPayload(req2))
	r, _ = s.Handle(frame("p-13", "helper.provision", sess, req2))
	if r.OK == nil || *r.OK || r.Error.Code != provision.CatBusy {
		t.Fatalf("provision while connected = %+v", r)
	}

	r, _ = s.Handle(frame("p-14", "engine.stop", sess, nil))
	if p := payloadMap(t, r); p["state"] != "DISCONNECTED" {
		t.Fatalf("stop payload = %v", p)
	}
	if backend.routes != 0 {
		t.Fatalf("routes residue = %d", backend.routes)
	}
}
