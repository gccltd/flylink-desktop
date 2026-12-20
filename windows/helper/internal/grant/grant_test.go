package grant

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"math/big"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

// testIssuer mints grants the way the backend sub-line will: ES256,
// low-s, JWS-compact, FLGRANT typ. Keys are generated in-process only.
type testIssuer struct {
	priv *ecdsa.PrivateKey
	kid  string
	now  int64
}

func newIssuer(t *testing.T) *testIssuer {
	t.Helper()
	priv, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	return &testIssuer{priv: priv, kid: "test-key-1", now: 1_800_000_000}
}

func (i *testIssuer) sign(t *testing.T, header, payload map[string]any) string {
	t.Helper()
	hb, _ := json.Marshal(header)
	pb, _ := json.Marshal(payload)
	h := base64.RawURLEncoding.EncodeToString(hb)
	p := base64.RawURLEncoding.EncodeToString(pb)
	digest := sha256.Sum256([]byte(h + "." + p))
	r, s, err := ecdsa.Sign(rand.Reader, i.priv, digest[:])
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
	return h + "." + p + "." + base64.RawURLEncoding.EncodeToString(sig)
}

var testConfig = []byte(`{"version":1,"endpoint":"203.0.113.7"}`)

func (i *testIssuer) payload(c Challenge) map[string]any {
	sum := sha256.Sum256(testConfig)
	return map[string]any{
		"schema_version": "1", "signature_format": "jws-compact",
		"issuer": "flylink-test-issuer", "subject": "acct-1",
		"audience": "windows", "grant_id": "grant-1",
		"session_id": c.SessionID, "challenge_id": c.ID,
		"device_id": "dev-1", "device_key_id": "devkey-1",
		"config_hash": hex.EncodeToString(sum[:]), "config_version": "cfg-1",
		"entitlement_version": 3,
		"issued_at":           i.now, "not_before": i.now, "expires_at": i.now + 300,
		"challenge_nonce":          c.Nonce,
		"global_revocation_epoch":  1,
		"account_revocation_epoch": 1,
		"device_revocation_epoch":  1,
		"key_id":                   i.kid,
	}
}

func (i *testIssuer) header() map[string]any {
	return map[string]any{"alg": "ES256", "kid": i.kid, "typ": "FLGRANT"}
}

func (i *testIssuer) verifier(t *testing.T) *Verifier {
	t.Helper()
	v, err := NewVerifier(Config{
		Issuer:      "flylink-test-issuer",
		Keys:        []TrustedKey{{KeyID: i.kid, PublicKey: &i.priv.PublicKey}},
		DeviceID:    "dev-1",
		DeviceKeyID: "devkey-1",
		Now:         func() time.Time { return time.Unix(i.now, 0) },
	})
	if err != nil {
		t.Fatal(err)
	}
	return v
}

// fresh returns a verifier + challenge + a valid grant for it.
func fresh(t *testing.T) (*testIssuer, *Verifier, Challenge, string) {
	t.Helper()
	i := newIssuer(t)
	v := i.verifier(t)
	c, err := v.NewChallenge()
	if err != nil {
		t.Fatal(err)
	}
	return i, v, c, i.sign(t, i.header(), i.payload(c))
}

func TestValidGrantVerifiesAndConsumesOnce(t *testing.T) {
	_, v, _, tok := fresh(t)
	claims, err := v.VerifyAndConsume(tok, testConfig)
	if err != nil {
		t.Fatalf("valid grant rejected: %v", err)
	}
	if claims.GrantID != "grant-1" || claims.DeviceID != "dev-1" {
		t.Fatalf("claims = %+v", claims)
	}
	// Replay of the same token: challenge already consumed.
	if _, err := v.VerifyAndConsume(tok, testConfig); CategoryOf(err) != CatChallengeReplay {
		t.Fatalf("replay category = %v, want %s", err, CatChallengeReplay)
	}
}

func TestRejectionCategories(t *testing.T) {
	cases := []struct {
		name   string
		mutate func(i *testIssuer, v *Verifier, c Challenge, p map[string]any, h map[string]any) (string, []byte)
		want   string
	}{
		{"empty token", func(i *testIssuer, v *Verifier, c Challenge, p, h map[string]any) (string, []byte) {
			return "", testConfig
		}, CatMalformed},
		{"two segments", func(i *testIssuer, v *Verifier, c Challenge, p, h map[string]any) (string, []byte) {
			return "a.b", testConfig
		}, CatMalformed},
		{"oversize", func(i *testIssuer, v *Verifier, c Challenge, p, h map[string]any) (string, []byte) {
			return strings.Repeat("a", MaxTokenBytes+1), testConfig
		}, CatMalformed},
		{"unknown field", func(i *testIssuer, v *Verifier, c Challenge, p, h map[string]any) (string, []byte) {
			p["extra"] = 1
			return i.sign(t, h, p), testConfig
		}, CatMalformed},
		{"missing field", func(i *testIssuer, v *Verifier, c Challenge, p, h map[string]any) (string, []byte) {
			delete(p, "device_id")
			return i.sign(t, h, p), testConfig
		}, CatMalformed},
		{"wrong schema", func(i *testIssuer, v *Verifier, c Challenge, p, h map[string]any) (string, []byte) {
			p["schema_version"] = "2"
			return i.sign(t, h, p), testConfig
		}, CatMalformed},
		{"alg none", func(i *testIssuer, v *Verifier, c Challenge, p, h map[string]any) (string, []byte) {
			h["alg"] = "none"
			return i.sign(t, h, p), testConfig
		}, CatAlg},
		{"alg EdDSA downgrade", func(i *testIssuer, v *Verifier, c Challenge, p, h map[string]any) (string, []byte) {
			h["alg"] = "EdDSA"
			return i.sign(t, h, p), testConfig
		}, CatAlg},
		{"wrong typ", func(i *testIssuer, v *Verifier, c Challenge, p, h map[string]any) (string, []byte) {
			h["typ"] = "JWT"
			return i.sign(t, h, p), testConfig
		}, CatAlg},
		{"unknown kid", func(i *testIssuer, v *Verifier, c Challenge, p, h map[string]any) (string, []byte) {
			h["kid"] = "other-key"
			p["key_id"] = "other-key"
			return i.sign(t, h, p), testConfig
		}, CatUnknownKey},
		{"kid mismatch payload", func(i *testIssuer, v *Verifier, c Challenge, p, h map[string]any) (string, []byte) {
			p["key_id"] = "other-key"
			return i.sign(t, h, p), testConfig
		}, CatUnknownKey},
		{"tampered payload", func(i *testIssuer, v *Verifier, c Challenge, p, h map[string]any) (string, []byte) {
			tok := i.sign(t, h, p)
			p["subject"] = "acct-2"
			pb, _ := json.Marshal(p)
			seg := strings.Split(tok, ".")
			return seg[0] + "." + base64.RawURLEncoding.EncodeToString(pb) + "." + seg[2], testConfig
		}, CatSignature},
		{"wrong issuer", func(i *testIssuer, v *Verifier, c Challenge, p, h map[string]any) (string, []byte) {
			p["issuer"] = "evil"
			return i.sign(t, h, p), testConfig
		}, CatIssuer},
		{"macos audience", func(i *testIssuer, v *Verifier, c Challenge, p, h map[string]any) (string, []byte) {
			p["audience"] = "macos-packet-tunnel-provider"
			return i.sign(t, h, p), testConfig
		}, CatAudience},
		{"ttl over cap", func(i *testIssuer, v *Verifier, c Challenge, p, h map[string]any) (string, []byte) {
			p["expires_at"] = i.now + 301
			return i.sign(t, h, p), testConfig
		}, CatTimeWindow},
		{"time order", func(i *testIssuer, v *Verifier, c Challenge, p, h map[string]any) (string, []byte) {
			p["not_before"] = i.now - 10
			return i.sign(t, h, p), testConfig
		}, CatTimeWindow},
		{"future issued", func(i *testIssuer, v *Verifier, c Challenge, p, h map[string]any) (string, []byte) {
			p["issued_at"] = i.now + 3600
			p["not_before"] = i.now + 3600
			p["expires_at"] = i.now + 3900
			return i.sign(t, h, p), testConfig
		}, CatTimeWindow},
		{"not yet valid", func(i *testIssuer, v *Verifier, c Challenge, p, h map[string]any) (string, []byte) {
			p["issued_at"] = i.now - 300
			p["not_before"] = i.now + 120
			p["expires_at"] = i.now // ttl = 300, order ok? issued<=nbf fails -> adjust below
			p["expires_at"] = i.now + 0
			// issued=i.now-300, nbf=i.now+120, exp must be >= nbf and ttl<=300 impossible;
			// use issued=now, nbf=now+120, exp=now+300 instead.
			p["issued_at"] = i.now
			p["expires_at"] = i.now + 300
			return i.sign(t, h, p), testConfig
		}, CatNotYetValid},
		{"expired", func(i *testIssuer, v *Verifier, c Challenge, p, h map[string]any) (string, []byte) {
			p["issued_at"] = i.now - 1000
			p["not_before"] = i.now - 1000
			p["expires_at"] = i.now - 700
			return i.sign(t, h, p), testConfig
		}, CatExpired},
		{"challenge nonce mismatch", func(i *testIssuer, v *Verifier, c Challenge, p, h map[string]any) (string, []byte) {
			p["challenge_nonce"] = strings.Repeat("A", 43)
			return i.sign(t, h, p), testConfig
		}, CatChallenge},
		{"device mismatch", func(i *testIssuer, v *Verifier, c Challenge, p, h map[string]any) (string, []byte) {
			p["device_id"] = "dev-2"
			return i.sign(t, h, p), testConfig
		}, CatDevice},
		{"device key mismatch", func(i *testIssuer, v *Verifier, c Challenge, p, h map[string]any) (string, []byte) {
			p["device_key_id"] = "devkey-2"
			return i.sign(t, h, p), testConfig
		}, CatDevice},
		{"config bytes differ", func(i *testIssuer, v *Verifier, c Challenge, p, h map[string]any) (string, []byte) {
			return i.sign(t, h, p), []byte(`{"version":1,"endpoint":"198.51.100.9"}`)
		}, CatConfig},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			i := newIssuer(t)
			v := i.verifier(t)
			c, err := v.NewChallenge()
			if err != nil {
				t.Fatal(err)
			}
			tok, cfg := tc.mutate(i, v, c, i.payload(c), i.header())
			if _, err := v.VerifyAndConsume(tok, cfg); CategoryOf(err) != tc.want {
				t.Fatalf("category = %v, want %s", err, tc.want)
			}
			// A rejected grant must not consume the challenge: the valid
			// grant for the same challenge still verifies afterwards,
			// except when the mutation itself broke the challenge triple
			// expectation (still unconsumed, so this holds generally).
			valid := i.sign(t, i.header(), i.payload(c))
			if _, err := v.VerifyAndConsume(valid, testConfig); err != nil {
				t.Fatalf("challenge wrongly consumed by rejected grant: %v", err)
			}
		})
	}
}

func TestDuplicateKeyRejected(t *testing.T) {
	i, v, c, _ := fresh(t)
	p := i.payload(c)
	pb, _ := json.Marshal(p)
	// Hand-build payload JSON with a duplicate issuer key.
	dup := strings.Replace(string(pb), `"issuer":"flylink-test-issuer"`,
		`"issuer":"flylink-test-issuer","issuer":"flylink-test-issuer"`, 1)
	hb, _ := json.Marshal(i.header())
	h := base64.RawURLEncoding.EncodeToString(hb)
	body := base64.RawURLEncoding.EncodeToString([]byte(dup))
	digest := sha256.Sum256([]byte(h + "." + body))
	r, s, _ := ecdsa.Sign(rand.Reader, i.priv, digest[:])
	half := new(big.Int).Rsh(elliptic.P256().Params().N, 1)
	if s.Cmp(half) > 0 {
		s = new(big.Int).Sub(elliptic.P256().Params().N, s)
	}
	sig := make([]byte, 64)
	r.FillBytes(sig[:32])
	s.FillBytes(sig[32:])
	tok := h + "." + body + "." + base64.RawURLEncoding.EncodeToString(sig)
	if _, err := v.VerifyAndConsume(tok, testConfig); CategoryOf(err) != CatMalformed {
		t.Fatalf("duplicate key category = %v", err)
	}
}

func TestHighSRejected(t *testing.T) {
	i, v, _, tok := fresh(t)
	seg := strings.Split(tok, ".")
	sig, _ := base64.RawURLEncoding.DecodeString(seg[2])
	s := new(big.Int).SetBytes(sig[32:])
	high := new(big.Int).Sub(elliptic.P256().Params().N, s) // malleated twin
	high.FillBytes(sig[32:])
	malleated := seg[0] + "." + seg[1] + "." + base64.RawURLEncoding.EncodeToString(sig)
	if _, err := v.VerifyAndConsume(malleated, testConfig); CategoryOf(err) != CatSignature {
		t.Fatalf("high-s category = %v", err)
	}
	_ = i
}

func TestNoChallengeAndExpiredChallenge(t *testing.T) {
	i := newIssuer(t)
	v := i.verifier(t)
	// Grant minted against a challenge this verifier never issued.
	other := i.verifier(t)
	c, _ := other.NewChallenge()
	tok := i.sign(t, i.header(), i.payload(c))
	if _, err := v.VerifyAndConsume(tok, testConfig); CategoryOf(err) != CatChallenge {
		t.Fatalf("no-challenge category = %v", err)
	}
	// Expired challenge.
	c2, _ := v.NewChallenge()
	tok2 := i.sign(t, i.header(), i.payload(c2))
	i.now += ChallengeTTLSec + 1
	// Grant itself is still within TTL+skew? issued at old now, exp old+300,
	// now=old+181 -> grant valid, challenge expired.
	if _, err := v.VerifyAndConsume(tok2, testConfig); CategoryOf(err) != CatChallengeExpired {
		t.Fatalf("expired-challenge category = %v", err)
	}
}

func TestEpochRollbackAndFloors(t *testing.T) {
	i, v, c, tok := fresh(t)
	if _, err := v.VerifyAndConsume(tok, testConfig); err != nil {
		t.Fatal(err)
	}
	// Next grant with a lower account epoch (revocation rollback) dies.
	c2, _ := v.NewChallenge()
	p := i.payload(c2)
	p["grant_id"] = "grant-2"
	p["account_revocation_epoch"] = 0
	if _, err := v.VerifyAndConsume(i.sign(t, i.header(), p), testConfig); CategoryOf(err) != CatRevoked {
		t.Fatalf("epoch rollback category = %v", err)
	}
	// Higher epoch accepted and raises the floor; forged high epoch in a
	// grant that fails another step must not poison the floor.
	c3, _ := v.NewChallenge()
	p3 := i.payload(c3)
	p3["grant_id"] = "grant-3"
	p3["account_revocation_epoch"] = 99
	p3["device_id"] = "dev-2" // fails step 7
	if _, err := v.VerifyAndConsume(i.sign(t, i.header(), p3), testConfig); CategoryOf(err) != CatDevice {
		t.Fatalf("forged grant category = %v", err)
	}
	if got := v.Epochs().Account["acct-1"]; got != 1 {
		t.Fatalf("epoch floor poisoned: %d", got)
	}
	_ = c
}

func TestGrantIDReplayWithFreshChallenge(t *testing.T) {
	i, v, _, tok := fresh(t)
	if _, err := v.VerifyAndConsume(tok, testConfig); err != nil {
		t.Fatal(err)
	}
	c2, _ := v.NewChallenge()
	p := i.payload(c2) // same grant_id "grant-1"
	if _, err := v.VerifyAndConsume(i.sign(t, i.header(), p), testConfig); CategoryOf(err) != CatChallengeReplay {
		t.Fatalf("grant_id replay category = %v", err)
	}
}

func TestKeyValidityWindowAndRotation(t *testing.T) {
	i := newIssuer(t)
	v, err := NewVerifier(Config{
		Issuer: "flylink-test-issuer",
		Keys: []TrustedKey{
			{KeyID: "old", PublicKey: &i.priv.PublicKey, NotAfter: i.now - 1},
			{KeyID: i.kid, PublicKey: &i.priv.PublicKey, NotBefore: i.now - 10},
		},
		DeviceID: "dev-1", DeviceKeyID: "devkey-1",
		Now: func() time.Time { return time.Unix(i.now, 0) },
	})
	if err != nil {
		t.Fatal(err)
	}
	c, _ := v.NewChallenge()
	p := i.payload(c)
	p["key_id"] = "old"
	h := i.header()
	h["kid"] = "old"
	if _, err := v.VerifyAndConsume(i.sign(t, h, p), testConfig); CategoryOf(err) != CatUnknownKey {
		t.Fatalf("expired key category = %v", err)
	}
	// New key in window verifies.
	c2, _ := v.NewChallenge()
	if _, err := v.VerifyAndConsume(i.sign(t, i.header(), i.payload(c2)), testConfig); err != nil {
		t.Fatalf("rotated key grant rejected: %v", err)
	}
}

func TestNotConfigured(t *testing.T) {
	if _, err := NewVerifier(Config{}); CategoryOf(err) != CatNotConfigured {
		t.Fatalf("empty config category = %v", err)
	}
}

func TestParseTrustedKeysJSON(t *testing.T) {
	i := newIssuer(t)
	x := base64.RawURLEncoding.EncodeToString(i.priv.PublicKey.X.Bytes())
	y := base64.RawURLEncoding.EncodeToString(i.priv.PublicKey.Y.Bytes())
	data, _ := json.Marshal([]map[string]any{{"key_id": i.kid, "x": x, "y": y}})
	keys, err := ParseTrustedKeysJSON(data)
	if err != nil || len(keys) != 1 {
		t.Fatalf("parse keys: %v %v", keys, err)
	}
	// Off-curve point rejected.
	bad, _ := json.Marshal([]map[string]any{{"key_id": "k", "x": x, "y": x}})
	if _, err := ParseTrustedKeysJSON(bad); err == nil {
		t.Fatal("off-curve key accepted")
	}
}

func TestFileEpochStoreRoundTrip(t *testing.T) {
	store := FileEpochStore{Path: filepath.Join(t.TempDir(), "sub", "epochs.json")}
	e, err := store.Load()
	if err != nil || e.Global != 0 {
		t.Fatalf("empty load: %+v %v", e, err)
	}
	want := Epochs{Global: 2, Account: map[string]int64{"a": 3}, Device: map[string]int64{"d": 4}}
	if err := store.Save(want); err != nil {
		t.Fatal(err)
	}
	got, err := store.Load()
	if err != nil || got.Global != 2 || got.Account["a"] != 3 || got.Device["d"] != 4 {
		t.Fatalf("round trip: %+v %v", got, err)
	}
}

func TestWindowsServiceAudienceRejected(t *testing.T) {
	// Contract v1: audience is single-valued "windows"; the POC
	// spelling must not verify (dual-accept removed).
	i, v, c, _ := fresh(t)
	p := i.payload(c)
	p["audience"] = "windows-service"
	if _, err := v.VerifyAndConsume(i.sign(t, i.header(), p), testConfig); CategoryOf(err) != CatAudience {
		t.Fatalf("windows-service audience category = %v", err)
	}
}
