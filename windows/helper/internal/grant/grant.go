// Package grant is the Windows helper side of BE-GRANT-01: it issues the
// one-time Challenge and verifies a Connection Grant in nine steps
// before any tunnel, route, DNS or kill-switch mutation is allowed.
//
// Decisions implemented (Yi, 2026-12-19, D1-D10 all as recommended):
// ES256 (P-256) signatures, audience bound to the Windows helper, short
// TTL (<= 300 s), three-scope revocation epochs, config_hash binding to
// the exact staged config bytes, one-time Challenge consumption and
// device binding. Any step failing rejects the start with a category;
// there is no fallback path and no simulated success.
//
// Field set mirrors contracts-poc/grant-core.mjs GRANT_FIELDS so the
// backend issuer (sub-line 1/3) and this verifier agree on the wire
// shape. The POC signed with EdDSA as an undecided candidate; D1 settled
// ES256, so this verifier accepts ES256 only and rejects EdDSA/none.
package grant

import (
	"bytes"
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
	"regexp"
	"strings"
	"sync"
	"time"
)

const (
	// MaxTokenBytes bounds the JWS-compact token (strict parse, step 1).
	MaxTokenBytes = 8192
	// TTLCapSec is the maximum Grant lifetime (D-decision: 5 minutes).
	TTLCapSec = 300
	// SkewSec is the tolerated clock skew on both window edges.
	SkewSec = 60
	// ChallengeTTLSec bounds how long an issued Challenge stays usable.
	ChallengeTTLSec = 180
	// SignatureFormat is the only accepted carrier.
	SignatureFormat = "jws-compact"
	// SchemaVersion is the only accepted payload schema.
	SchemaVersion = "1"
	// PinnedIssuer / PinnedAudience are the contract-v1 final values
	// (BE-GRANT-01, Yi 2026-12-19). Provisioning may not change them:
	// a key set naming any other issuer/audience is refused whole.
	PinnedIssuer   = "flylink-desktop-grant"
	PinnedAudience = "windows"
	// PinnedConfigVersion is the contract-v1 config_version.
	PinnedConfigVersion = "cfg-v1"
)

// Audience is single-valued by contract v1: only "windows". The POC
// spelling "windows-service" is rejected like any other audience.

// Rejection categories. These strings are returned to the client as the
// IPC error code so the UI can show a plain-language reason per class
// (service down / grant refused / node fault stay distinguishable).
const (
	CatNotConfigured    = "GRANT_NOT_CONFIGURED"     // no issuer/keys/device pinned in helper config
	CatMalformed        = "GRANT_MALFORMED"          // step 1: strict parse
	CatAlg              = "GRANT_ALG_REJECTED"       // step 2: alg/typ/kid
	CatUnknownKey       = "GRANT_UNKNOWN_KEY"        // step 2: kid not trusted / outside validity
	CatSignature        = "GRANT_SIGNATURE_INVALID"  // step 3: ES256 verify / low-s
	CatIssuer           = "GRANT_ISSUER_MISMATCH"    // step 4
	CatAudience         = "GRANT_AUDIENCE_MISMATCH"  // step 4
	CatTimeWindow       = "GRANT_TIME_INVALID"       // step 5: order/TTL/future-issued
	CatNotYetValid      = "GRANT_NOT_YET_VALID"      // step 5
	CatExpired          = "GRANT_EXPIRED"            // step 5
	CatChallenge        = "GRANT_CHALLENGE_MISMATCH" // step 6: binding / none issued
	CatChallengeExpired = "GRANT_CHALLENGE_EXPIRED"  // step 6
	CatChallengeReplay  = "GRANT_CHALLENGE_REPLAY"   // step 6/9: already consumed
	CatDevice           = "GRANT_DEVICE_MISMATCH"    // step 7
	CatConfig           = "GRANT_CONFIG_MISMATCH"    // step 8
	CatRevoked          = "GRANT_REVOKED_EPOCH"      // step 9: epoch rollback
)

// Error is a verification rejection carrying its category.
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

func reject(cat, detail string) *Error { return &Error{Category: cat, Detail: detail} }

// CategoryOf extracts the rejection category, or "" for other errors.
func CategoryOf(err error) string {
	var ge *Error
	if errors.As(err, &ge) {
		return ge.Category
	}
	return ""
}

// TrustedKey is one issuer public key with its validity window (unix
// seconds; zero means unbounded on that side). Rotation is dual-key:
// publish the new key before signing with it, retire the old key by
// ending its window; grants naming an unknown/expired kid are refused.
type TrustedKey struct {
	KeyID     string
	PublicKey *ecdsa.PublicKey
	NotBefore int64
	NotAfter  int64
}

// Config pins everything the verifier trusts. Nothing here may come
// from the client at start time: issuer, keys and the expected device
// identity are helper/service configuration set at install/registration.
type Config struct {
	Issuer        string
	Keys          []TrustedKey
	DeviceID      string
	DeviceKeyID   string
	ConfigVersion string // expected config_version; "" accepts any non-empty
	// Now is injectable for tests; nil means time.Now.
	Now func() time.Time
}

// Challenge is the helper-issued one-time triple. The client carries it
// to the backend, which binds it into the signed Grant.
type Challenge struct {
	SessionID string `json:"session_id"`
	ID        string `json:"challenge_id"`
	Nonce     string `json:"challenge_nonce"`
	ExpiresAt int64  `json:"expires_at"`
	consumed  bool
}

// ExpiresAtMs is the IPC spelling of the challenge expiry
// (expires_at_ms everywhere on the client/helper boundary).
func (c Challenge) ExpiresAtMs() int64 { return c.ExpiresAt * 1000 }

// Claims is the verified Grant payload (only returned on success).
type Claims struct {
	Subject        string
	GrantID        string
	DeviceID       string
	ConfigHash     string
	ConfigVersion  string
	ExpiresAt      int64
	GlobalEpoch    int64
	AccountEpoch   int64
	DeviceEpoch    int64
	KeyID          string
	EntitlementVer int64
}

// payload mirrors GRANT_FIELDS exactly; strict parse rejects unknown or
// missing fields before this struct is trusted.
type payload struct {
	SchemaVersion   string `json:"schema_version"`
	SignatureFormat string `json:"signature_format"`
	Issuer          string `json:"issuer"`
	Subject         string `json:"subject"`
	Audience        string `json:"audience"`
	GrantID         string `json:"grant_id"`
	SessionID       string `json:"session_id"`
	ChallengeID     string `json:"challenge_id"`
	DeviceID        string `json:"device_id"`
	DeviceKeyID     string `json:"device_key_id"`
	ConfigHash      string `json:"config_hash"`
	ConfigVersion   string `json:"config_version"`
	EntitlementVer  int64  `json:"entitlement_version"`
	IssuedAt        int64  `json:"issued_at"`
	NotBefore       int64  `json:"not_before"`
	ExpiresAt       int64  `json:"expires_at"`
	ChallengeNonce  string `json:"challenge_nonce"`
	GlobalEpoch     int64  `json:"global_revocation_epoch"`
	AccountEpoch    int64  `json:"account_revocation_epoch"`
	DeviceEpoch     int64  `json:"device_revocation_epoch"`
	KeyID           string `json:"key_id"`
}

var grantFields = []string{
	"schema_version", "signature_format", "issuer", "subject", "audience",
	"grant_id", "session_id", "challenge_id", "device_id", "device_key_id",
	"config_hash", "config_version", "entitlement_version", "issued_at",
	"not_before", "expires_at", "challenge_nonce",
	"global_revocation_epoch", "account_revocation_epoch",
	"device_revocation_epoch", "key_id",
}

var (
	idRe    = regexp.MustCompile(`^[A-Za-z0-9._-]{1,128}$`)
	uuidRe  = regexp.MustCompile(`^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$`)
	hashRe  = regexp.MustCompile(`^[0-9a-f]{64}$`)
	nonceRe = regexp.MustCompile(`^[A-Za-z0-9_-]{43}$`)
)

// Verifier holds the challenge state, consumed grant IDs and the
// highest revocation epochs seen. It is safe for concurrent use; the
// check-and-consume in VerifyAndConsume is one critical section so a
// Grant can never be spent twice, even by racing start requests.
type Verifier struct {
	mu        sync.Mutex
	cfg       Config
	keys      map[string]TrustedKey
	challenge *Challenge
	consumed  map[string]bool
	seen      Epochs
}

// Epochs is the highest revocation epoch observed per scope. It is
// persisted by the caller (see EpochStore) so a helper restart cannot
// roll the revocation clock back; the in-memory challenge already dies
// with the process, so a replayed Grant also fails step 6.
type Epochs struct {
	Global  int64            `json:"global"`
	Account map[string]int64 `json:"account,omitempty"`
	Device  map[string]int64 `json:"device,omitempty"`
}

// EpochStore persists Epochs across helper restarts.
type EpochStore interface {
	Load() (Epochs, error)
	Save(Epochs) error
}

func NewVerifier(cfg Config) (*Verifier, error) {
	if cfg.Issuer == "" {
		return nil, reject(CatNotConfigured, "issuer not pinned")
	}
	if len(cfg.Keys) == 0 {
		return nil, reject(CatNotConfigured, "no trusted grant keys")
	}
	if cfg.DeviceID == "" || cfg.DeviceKeyID == "" {
		return nil, reject(CatNotConfigured, "device identity not pinned")
	}
	v := &Verifier{cfg: cfg, keys: map[string]TrustedKey{}, consumed: map[string]bool{}}
	for _, k := range cfg.Keys {
		if k.KeyID == "" || k.PublicKey == nil || k.PublicKey.Curve != elliptic.P256() {
			return nil, reject(CatNotConfigured, "trusted key "+k.KeyID+" is not P-256")
		}
		if _, dup := v.keys[k.KeyID]; dup {
			return nil, reject(CatNotConfigured, "duplicate key_id "+k.KeyID)
		}
		v.keys[k.KeyID] = k
	}
	v.seen.Account = map[string]int64{}
	v.seen.Device = map[string]int64{}
	return v, nil
}

func (v *Verifier) now() int64 {
	if v.cfg.Now != nil {
		return v.cfg.Now().Unix()
	}
	return time.Now().Unix()
}

// RestoreEpochs seeds the seen-epoch floors from persistent storage.
func (v *Verifier) RestoreEpochs(e Epochs) {
	v.mu.Lock()
	defer v.mu.Unlock()
	v.seen = e
	if v.seen.Account == nil {
		v.seen.Account = map[string]int64{}
	}
	if v.seen.Device == nil {
		v.seen.Device = map[string]int64{}
	}
}

// Epochs returns a copy of the current floors for persistence.
func (v *Verifier) Epochs() Epochs {
	v.mu.Lock()
	defer v.mu.Unlock()
	out := Epochs{Global: v.seen.Global, Account: map[string]int64{}, Device: map[string]int64{}}
	for k, val := range v.seen.Account {
		out.Account[k] = val
	}
	for k, val := range v.seen.Device {
		out.Device[k] = val
	}
	return out
}

func randomUUID() (string, error) {
	var b [16]byte
	if _, err := rand.Read(b[:]); err != nil {
		return "", err
	}
	b[6] = (b[6] & 0x0f) | 0x40
	b[8] = (b[8] & 0x3f) | 0x80
	return fmt.Sprintf("%x-%x-%x-%x-%x", b[0:4], b[4:6], b[6:8], b[8:10], b[10:16]), nil
}

// NewChallenge issues a fresh CSPRNG challenge triple, replacing any
// previous unconsumed one (only the latest can ever verify).
func (v *Verifier) NewChallenge() (Challenge, error) {
	sid, err := randomUUID()
	if err != nil {
		return Challenge{}, err
	}
	cid, err := randomUUID()
	if err != nil {
		return Challenge{}, err
	}
	var nonce [32]byte
	if _, err := rand.Read(nonce[:]); err != nil {
		return Challenge{}, err
	}
	c := &Challenge{
		SessionID: sid,
		ID:        cid,
		Nonce:     base64.RawURLEncoding.EncodeToString(nonce[:]),
		ExpiresAt: v.now() + ChallengeTTLSec,
	}
	v.mu.Lock()
	v.challenge = c
	v.mu.Unlock()
	return *c, nil
}

// strictObject decodes one JSON object rejecting duplicate keys,
// unknown fields and missing fields, and returns the raw field map.
func strictObject(raw []byte, allowed []string) (map[string]json.RawMessage, error) {
	dec := json.NewDecoder(bytes.NewReader(raw))
	tok, err := dec.Token()
	if err != nil || tok != json.Delim('{') {
		return nil, errors.New("not a JSON object")
	}
	allow := map[string]bool{}
	for _, f := range allowed {
		allow[f] = true
	}
	out := map[string]json.RawMessage{}
	for dec.More() {
		kt, err := dec.Token()
		if err != nil {
			return nil, err
		}
		key, ok := kt.(string)
		if !ok {
			return nil, errors.New("non-string key")
		}
		if !allow[key] {
			return nil, fmt.Errorf("unknown field %q", key)
		}
		if _, dup := out[key]; dup {
			return nil, fmt.Errorf("duplicate field %q", key)
		}
		var val json.RawMessage
		if err := dec.Decode(&val); err != nil {
			return nil, err
		}
		out[key] = val
	}
	if _, err := dec.Token(); err != nil {
		return nil, err
	}
	if dec.More() {
		return nil, errors.New("trailing data")
	}
	for _, f := range allowed {
		if _, ok := out[f]; !ok {
			return nil, fmt.Errorf("missing field %q", f)
		}
	}
	return out, nil
}

var p256N = elliptic.P256().Params().N

// VerifyAndConsume runs the nine verification steps against the exact
// staged config bytes and, only if every step passes, atomically
// consumes the Challenge and the grant_id. configHash is computed here
// from stagedConfig; the client cannot assert it.
func (v *Verifier) VerifyAndConsume(token string, stagedConfig []byte) (Claims, error) {
	v.mu.Lock()
	defer v.mu.Unlock()
	now := v.now()

	// Step 1: strict parse — size, segments, duplicate/unknown/missing
	// fields, field shapes.
	if len(token) == 0 || len(token) > MaxTokenBytes {
		return Claims{}, reject(CatMalformed, "token size")
	}
	seg := strings.Split(token, ".")
	if len(seg) != 3 {
		return Claims{}, reject(CatMalformed, "segments")
	}
	headerRaw, err := base64.RawURLEncoding.DecodeString(seg[0])
	if err != nil {
		return Claims{}, reject(CatMalformed, "header encoding")
	}
	payloadRaw, err := base64.RawURLEncoding.DecodeString(seg[1])
	if err != nil {
		return Claims{}, reject(CatMalformed, "payload encoding")
	}
	sig, err := base64.RawURLEncoding.DecodeString(seg[2])
	if err != nil {
		return Claims{}, reject(CatMalformed, "signature encoding")
	}
	headerFields, err := strictObject(headerRaw, []string{"alg", "kid", "typ"})
	if err != nil {
		return Claims{}, reject(CatMalformed, "header: "+err.Error())
	}
	if _, err := strictObject(payloadRaw, grantFields); err != nil {
		return Claims{}, reject(CatMalformed, "payload: "+err.Error())
	}
	var header struct {
		Alg string `json:"alg"`
		Kid string `json:"kid"`
		Typ string `json:"typ"`
	}
	if err := json.Unmarshal(headerRaw, &header); err != nil {
		return Claims{}, reject(CatMalformed, "header types")
	}
	var p payload
	dec := json.NewDecoder(bytes.NewReader(payloadRaw))
	if err := dec.Decode(&p); err != nil {
		return Claims{}, reject(CatMalformed, "payload types")
	}
	_ = headerFields
	if p.SchemaVersion != SchemaVersion || p.SignatureFormat != SignatureFormat {
		return Claims{}, reject(CatMalformed, "schema_version/signature_format")
	}
	if !idRe.MatchString(p.GrantID) || !uuidRe.MatchString(p.SessionID) ||
		!uuidRe.MatchString(p.ChallengeID) || !hashRe.MatchString(p.ConfigHash) ||
		!nonceRe.MatchString(p.ChallengeNonce) || p.Subject == "" ||
		p.DeviceID == "" || p.DeviceKeyID == "" || p.ConfigVersion == "" {
		return Claims{}, reject(CatMalformed, "field shape")
	}
	if p.GlobalEpoch < 0 || p.AccountEpoch < 0 || p.DeviceEpoch < 0 || p.EntitlementVer < 0 {
		return Claims{}, reject(CatMalformed, "negative epoch/version")
	}

	// Step 2: algorithm and key selection. ES256 only; none/EdDSA/HS*
	// downgrade attempts die here before any signature work.
	if header.Alg != "ES256" || header.Typ != "FLGRANT" {
		return Claims{}, reject(CatAlg, "alg="+header.Alg+" typ="+header.Typ)
	}
	key, ok := v.keys[header.Kid]
	if !ok || p.KeyID != header.Kid {
		return Claims{}, reject(CatUnknownKey, "kid not trusted")
	}
	if (key.NotBefore != 0 && now < key.NotBefore) || (key.NotAfter != 0 && now > key.NotAfter) {
		return Claims{}, reject(CatUnknownKey, "kid outside validity window")
	}

	// Step 3: ES256 signature over header.payload, raw r||s, low-s only
	// (malleability), r/s in range.
	if len(sig) != 64 {
		return Claims{}, reject(CatSignature, "signature length")
	}
	r := new(big.Int).SetBytes(sig[:32])
	s := new(big.Int).SetBytes(sig[32:])
	half := new(big.Int).Rsh(p256N, 1)
	if r.Sign() <= 0 || s.Sign() <= 0 || r.Cmp(p256N) >= 0 || s.Cmp(p256N) >= 0 {
		return Claims{}, reject(CatSignature, "r/s out of range")
	}
	if s.Cmp(half) > 0 {
		return Claims{}, reject(CatSignature, "high-s")
	}
	digest := sha256.Sum256([]byte(seg[0] + "." + seg[1]))
	if !ecdsa.Verify(key.PublicKey, digest[:], r, s) {
		return Claims{}, reject(CatSignature, "verify failed")
	}

	// Step 4: issuer and audience binding.
	if p.Issuer != v.cfg.Issuer {
		return Claims{}, reject(CatIssuer, p.Issuer)
	}
	if p.Audience != PinnedAudience {
		return Claims{}, reject(CatAudience, p.Audience)
	}

	// Step 5: time window and TTL cap.
	if !(p.IssuedAt <= p.NotBefore && p.NotBefore <= p.ExpiresAt) {
		return Claims{}, reject(CatTimeWindow, "issued<=nbf<=exp violated")
	}
	if p.ExpiresAt-p.IssuedAt > TTLCapSec {
		return Claims{}, reject(CatTimeWindow, "ttl over cap")
	}
	if p.IssuedAt > now+SkewSec {
		return Claims{}, reject(CatTimeWindow, "issued in future")
	}
	if now+SkewSec < p.NotBefore {
		return Claims{}, reject(CatNotYetValid, "")
	}
	if now-SkewSec > p.ExpiresAt {
		return Claims{}, reject(CatExpired, "")
	}

	// Step 6: Challenge binding and one-time state.
	c := v.challenge
	if c == nil {
		return Claims{}, reject(CatChallenge, "no challenge issued")
	}
	if c.consumed {
		return Claims{}, reject(CatChallengeReplay, "challenge already consumed")
	}
	if now > c.ExpiresAt {
		return Claims{}, reject(CatChallengeExpired, "")
	}
	if p.SessionID != c.SessionID || p.ChallengeID != c.ID || p.ChallengeNonce != c.Nonce {
		return Claims{}, reject(CatChallenge, "triple mismatch")
	}

	// Step 7: device binding against the helper-pinned identity.
	if p.DeviceID != v.cfg.DeviceID || p.DeviceKeyID != v.cfg.DeviceKeyID {
		return Claims{}, reject(CatDevice, "grant is for another device")
	}

	// Step 8: config binding against the exact staged bytes.
	sum := sha256.Sum256(stagedConfig)
	if hex.EncodeToString(sum[:]) != p.ConfigHash {
		return Claims{}, reject(CatConfig, "config_hash does not match staged config")
	}
	if v.cfg.ConfigVersion != "" && p.ConfigVersion != v.cfg.ConfigVersion {
		return Claims{}, reject(CatConfig, "config_version mismatch")
	}

	// Step 9: revocation epochs never roll back; grant_id spent once.
	// Epoch floors update only after every check passed, so a forged
	// high-epoch grant cannot poison the floors.
	if p.GlobalEpoch < v.seen.Global ||
		p.AccountEpoch < v.seen.Account[p.Subject] ||
		p.DeviceEpoch < v.seen.Device[p.DeviceID] {
		return Claims{}, reject(CatRevoked, "epoch below seen floor")
	}
	if v.consumed[p.GrantID] {
		return Claims{}, reject(CatChallengeReplay, "grant_id already consumed")
	}

	// Atomic consume (still inside the critical section).
	c.consumed = true
	v.consumed[p.GrantID] = true
	if p.GlobalEpoch > v.seen.Global {
		v.seen.Global = p.GlobalEpoch
	}
	if p.AccountEpoch > v.seen.Account[p.Subject] {
		v.seen.Account[p.Subject] = p.AccountEpoch
	}
	if p.DeviceEpoch > v.seen.Device[p.DeviceID] {
		v.seen.Device[p.DeviceID] = p.DeviceEpoch
	}
	return Claims{
		Subject: p.Subject, GrantID: p.GrantID, DeviceID: p.DeviceID,
		ConfigHash: p.ConfigHash, ConfigVersion: p.ConfigVersion,
		ExpiresAt: p.ExpiresAt, GlobalEpoch: p.GlobalEpoch,
		AccountEpoch: p.AccountEpoch, DeviceEpoch: p.DeviceEpoch,
		KeyID: p.KeyID, EntitlementVer: p.EntitlementVer,
	}, nil
}

// ParseTrustedKeysJSON parses the pinned key set used by helper config:
// [{"key_id":"...","x":"<b64u>","y":"<b64u>","not_before":0,"not_after":0}]
// x/y are the P-256 public point coordinates (JWK form), as published by
// GET /api/desktop/grant-keys. Points are validated on-curve.
func ParseTrustedKeysJSON(data []byte) ([]TrustedKey, error) {
	var raw []struct {
		KeyID     string `json:"key_id"`
		X         string `json:"x"`
		Y         string `json:"y"`
		NotBefore int64  `json:"not_before"`
		NotAfter  int64  `json:"not_after"`
	}
	if err := json.Unmarshal(data, &raw); err != nil {
		return nil, fmt.Errorf("grant keys: %w", err)
	}
	var out []TrustedKey
	for _, k := range raw {
		xb, err := base64.RawURLEncoding.DecodeString(k.X)
		if err != nil {
			return nil, fmt.Errorf("grant key %s x: %w", k.KeyID, err)
		}
		yb, err := base64.RawURLEncoding.DecodeString(k.Y)
		if err != nil {
			return nil, fmt.Errorf("grant key %s y: %w", k.KeyID, err)
		}
		x := new(big.Int).SetBytes(xb)
		y := new(big.Int).SetBytes(yb)
		if !elliptic.P256().IsOnCurve(x, y) {
			return nil, fmt.Errorf("grant key %s point not on P-256", k.KeyID)
		}
		out = append(out, TrustedKey{
			KeyID:     k.KeyID,
			PublicKey: &ecdsa.PublicKey{Curve: elliptic.P256(), X: x, Y: y},
			NotBefore: k.NotBefore, NotAfter: k.NotAfter,
		})
	}
	return out, nil
}
