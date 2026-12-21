package provision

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
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"testing"
	"time"

	"flylink/windows-helper/internal/grant"
)

func b64(b []byte) string { return base64.RawURLEncoding.EncodeToString(b) }

func coord(v *big.Int) string {
	b := make([]byte, 32)
	v.FillBytes(b)
	return b64(b)
}

type fakeFetcher struct {
	ks  KeySet
	err error
}

func (f *fakeFetcher) Fetch(ctx context.Context) (KeySet, error) { return f.ks, f.err }

type harness struct {
	now       time.Time
	issuer    *ecdsa.PrivateKey
	issuer2   *ecdsa.PrivateKey
	device    *ecdsa.PrivateKey
	deviceID  string
	fetcher   *fakeFetcher
	prov      *Provisioner
	applied   []State
	storePath string
}

func keyOf(id string, priv *ecdsa.PrivateKey, now time.Time, status string) Key {
	return Key{
		KeyID: id, Kty: "EC", Crv: "P-256",
		X: coord(priv.PublicKey.X), Y: coord(priv.PublicKey.Y),
		NotBefore: now.Unix() - 3600, NotAfter: now.Unix() + 86400,
		Status: status,
	}
}

func newHarness(t *testing.T) *harness {
	t.Helper()
	now := time.Unix(1_800_000_000, 0)
	mk := func() *ecdsa.PrivateKey {
		k, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
		if err != nil {
			t.Fatal(err)
		}
		return k
	}
	h := &harness{
		now: now, issuer: mk(), issuer2: mk(), device: mk(),
		deviceID:  "dev_11111111-2222-4333-8444-555555555555",
		storePath: filepath.Join(t.TempDir(), "sub", "provision.json"),
	}
	h.fetcher = &fakeFetcher{ks: KeySet{
		Issuer: grant.PinnedIssuer, Audience: grant.PinnedAudience,
		Keys: []Key{keyOf("key-1", h.issuer, now, "active")},
	}}
	h.prov = &Provisioner{
		Store:   Store{Path: h.storePath},
		Fetcher: h.fetcher,
		Now:     func() time.Time { return h.now },
		OnApply: func(st State) error {
			h.applied = append(h.applied, st)
			return nil
		},
	}
	return h
}

func (h *harness) request(t *testing.T) Request {
	t.Helper()
	c, err := h.prov.NewChallenge()
	if err != nil {
		t.Fatal(err)
	}
	x, y := coord(h.device.PublicKey.X), coord(h.device.PublicKey.Y)
	sum := sha256.Sum256([]byte(x + "." + y))
	req := Request{
		DeviceID: h.deviceID, DeviceKeyID: hex.EncodeToString(sum[:]),
		DeviceX: x, DeviceY: y,
		ChallengeID: c.ID, ChallengeNonce: c.Nonce,
		IssuedAtMs: h.now.UnixMilli(),
	}
	digest := sha256.Sum256(ProofPayload(req))
	r, s, err := ecdsa.Sign(rand.Reader, h.device, digest[:])
	if err != nil {
		t.Fatal(err)
	}
	sig := make([]byte, 64)
	r.FillBytes(sig[:32])
	s.FillBytes(sig[32:])
	req.ProofSignature = b64(sig)
	return req
}

func TestProvisionHappyPathPersistsAndReloads(t *testing.T) {
	h := newHarness(t)
	st, err := h.prov.Provision(context.Background(), h.request(t))
	if err != nil {
		t.Fatal(err)
	}
	if !st.Provisioned || st.DeviceID != h.deviceID || len(st.KeyIDs) != 1 ||
		st.Issuer != grant.PinnedIssuer || st.Audience != "windows" || st.KeysStale {
		t.Fatalf("status = %+v", st)
	}
	// Reload into a fresh provisioner (helper restart): state applies
	// without any fetch or env.
	p2 := &Provisioner{
		Store:   Store{Path: h.storePath},
		Fetcher: &fakeFetcher{err: errors.New("offline")},
		Now:     func() time.Time { return h.now },
	}
	loaded, err := p2.LoadPersisted()
	if err != nil || !loaded || !p2.Status().Provisioned {
		t.Fatalf("reload loaded=%v err=%v status=%+v", loaded, err, p2.Status())
	}
	// The reloaded state builds a working verifier.
	if _, err := h.applied[0].Verifier(); err != nil {
		t.Fatal(err)
	}
}

func TestProvisionRejectsBadProofAndReplay(t *testing.T) {
	h := newHarness(t)
	req := h.request(t)
	req.DeviceID = "dev_other" // proof no longer covers the request
	if _, err := h.prov.Provision(context.Background(), req); CategoryOf(err) != CatProofInvalid {
		t.Fatalf("tampered device category = %v", err)
	}
	// Challenge was consumed by the failed attempt: replaying the
	// original signed request must not succeed.
	orig := req
	orig.DeviceID = h.deviceID
	if _, err := h.prov.Provision(context.Background(), orig); CategoryOf(err) != CatChallenge {
		t.Fatalf("replay category = %v", err)
	}
	if h.prov.Status().Provisioned {
		t.Fatal("failed provision must not configure")
	}
}

func TestProvisionRejectsWrongKeySetContract(t *testing.T) {
	for name, mutate := range map[string]func(*KeySet){
		"issuer":   func(ks *KeySet) { ks.Issuer = "evil" },
		"audience": func(ks *KeySet) { ks.Audience = "windows-service" },
		"noActive": func(ks *KeySet) { ks.Keys[0].Status = "retired" },
		"offCurve": func(ks *KeySet) { ks.Keys[0].Y = ks.Keys[0].X },
		"blacklistedActive": func(ks *KeySet) {
			ks.BlacklistedKeyIDs = []string{"key-1"}
		},
	} {
		t.Run(name, func(t *testing.T) {
			h := newHarness(t)
			mutate(&h.fetcher.ks)
			if _, err := h.prov.Provision(context.Background(), h.request(t)); CategoryOf(err) != CatKeySetInvalid {
				t.Fatalf("category = %v", err)
			}
		})
	}
}

func TestRotationPinContinuityAndBlacklist(t *testing.T) {
	h := newHarness(t)
	if _, err := h.prov.Provision(context.Background(), h.request(t)); err != nil {
		t.Fatal(err)
	}
	// Rotation: key-2 active added, key-1 retired in window.
	h.fetcher.ks.Keys = []Key{
		keyOf("key-1", h.issuer, h.now, "retired"),
		keyOf("key-2", h.issuer2, h.now, "active"),
	}
	st, err := h.prov.Provision(context.Background(), h.request(t))
	if err != nil || len(st.KeyIDs) != 2 {
		t.Fatalf("rotation st=%+v err=%v", st, err)
	}
	// Pin mismatch: same key_id, different point => refuse whole,
	// previous state stays.
	h.fetcher.ks.Keys[1] = keyOf("key-2", h.issuer, h.now, "active")
	if _, err := h.prov.Provision(context.Background(), h.request(t)); CategoryOf(err) != CatPinMismatch {
		t.Fatalf("pin mismatch category = %v", err)
	}
	if got := h.prov.Status(); len(got.KeyIDs) != 2 {
		t.Fatalf("state changed after pin mismatch: %+v", got)
	}
	// Blacklist key-1 (compromised): dropped, key-2 remains.
	h.fetcher.ks.Keys = []Key{keyOf("key-2", h.issuer2, h.now, "active")}
	h.fetcher.ks.BlacklistedKeyIDs = []string{"key-1"}
	st, err = h.prov.Provision(context.Background(), h.request(t))
	if err != nil || len(st.KeyIDs) != 1 || st.KeyIDs[0] != "key-2" {
		t.Fatalf("blacklist st=%+v err=%v", st, err)
	}
}

func TestOfflineFallbackToPinnedSet(t *testing.T) {
	h := newHarness(t)
	// No pinned set + fetch failure: fail closed.
	h.fetcher.err = errors.New("dial timeout")
	if _, err := h.prov.Provision(context.Background(), h.request(t)); CategoryOf(err) != CatKeysUnavailable {
		t.Fatalf("category = %v", err)
	}
	h.fetcher.err = nil
	if _, err := h.prov.Provision(context.Background(), h.request(t)); err != nil {
		t.Fatal(err)
	}
	// Pinned set exists + fetch failure: proceed, keysStale=true.
	h.fetcher.err = errors.New("dial timeout")
	st, err := h.prov.Provision(context.Background(), h.request(t))
	if err != nil || !st.KeysStale || !st.Provisioned {
		t.Fatalf("stale fallback st=%+v err=%v", st, err)
	}
}

func TestValidateKeysURL(t *testing.T) {
	good := []string{
		DefaultKeysURL,
		"https://portal.flinkvpn.com/api/desktop/grant-keys",
		"http://127.0.0.1:8787/api/desktop/grant-keys",
		"http://localhost:8787/api/desktop/grant-keys",
	}
	for _, u := range good {
		if err := ValidateKeysURL(u); err != nil {
			t.Fatalf("good %s: %v", u, err)
		}
	}
	bad := []string{
		"https://evil.example/api/desktop/grant-keys",
		"http://portal.gccwebos.com/api/desktop/grant-keys",
		"https://portal.gccwebos.com/other",
		"ftp://portal.gccwebos.com/api/desktop/grant-keys",
		"https://user@portal.gccwebos.com/api/desktop/grant-keys",
	}
	for _, u := range bad {
		if err := ValidateKeysURL(u); err == nil {
			t.Fatalf("bad %s accepted", u)
		}
	}
}

func TestHTTPFetcherLoopback(t *testing.T) {
	h := newHarness(t)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/api/desktop/grant-keys" {
			w.WriteHeader(404)
			return
		}
		_ = json.NewEncoder(w).Encode(h.fetcher.ks)
	}))
	defer srv.Close()
	f := HTTPFetcher{URL: srv.URL + "/api/desktop/grant-keys"}
	ks, err := f.Fetch(context.Background())
	if err != nil || ks.Issuer != grant.PinnedIssuer || len(ks.Keys) != 1 {
		t.Fatalf("fetch ks=%+v err=%v", ks, err)
	}
	// Redirect to another host is refused.
	redir := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, "https://evil.example/api/desktop/grant-keys", http.StatusFound)
	}))
	defer redir.Close()
	f = HTTPFetcher{URL: redir.URL + "/api/desktop/grant-keys"}
	if _, err := f.Fetch(context.Background()); err == nil {
		t.Fatal("cross-host redirect accepted")
	}
	fmt.Println("fetcher ok")
}
