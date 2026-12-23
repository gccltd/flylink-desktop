// Package provision is the helper-side configuration provisioning for
// BE-GRANT-01: how issuer / public key set / device identity reach the
// privileged helper after the client registers its device, without
// environment variables and without trusting the pipe client with key
// material.
//
// Trust design (docs/BE-GRANT-PROVISIONING.md):
//
//   - The pipe client never supplies issuer, audience or public keys.
//     Issuer/audience/config_version are contract constants compiled
//     into the helper (grant.PinnedIssuer / PinnedAudience). The
//     client only triggers provisioning and proves possession of the
//     registered device private key (one-time provision challenge).
//   - The helper itself fetches GET /api/desktop/grant-keys over
//     HTTPS from a fixed origin (TLS is the trust anchor for the key
//     set; a same-user process that can talk to the pipe cannot
//     substitute its own signing key and forge Grants/config).
//   - Pinning/rotation: the fetched set is persisted in the helper
//     state dir. A later set that reuses a key_id with a different
//     public point is refused whole (pin mismatch). New key_ids
//     (rotation), retired keys inside their window and blacklisted
//     key_ids (dropped) are accepted from the fetched set only.
//   - Device binding: device_key_id must equal sha256("<x>.<y>") of
//     the presented device public key and the proof signature must
//     verify under that key over the one-time challenge. A fake
//     device_id/key pair is useless on its own: Grants still have to
//     be issued by the backend for a registered device and carry the
//     same device_id/device_key_id (grant step 7).
//   - Offline: if the fetch fails but a pinned set exists, provision
//     proceeds on the pinned set and reports keysStale=true. With no
//     pinned set it fails closed (PROVISION_KEYS_UNAVAILABLE).
//   - Mihomo/Wintun paths are never provisioned over IPC (the IPC
//     layer rejects path/command/url payloads). They are derived by
//     the helper from its own install directory; see cmd wiring.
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
	"io"
	"math/big"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
	"sync"
	"time"

	"flylink/windows-helper/internal/grant"
)

// DefaultKeysURL is the fixed grant-keys origin (same API origin the
// client uses for register/grants). The path is contract-fixed.
const DefaultKeysURL = "https://agent-control.flinkvpn.com/api/desktop/grant-keys"

// ChallengeTTLSec bounds a provision challenge.
const ChallengeTTLSec = 180

// Rejection categories (IPC error codes).
const (
	CatInvalid         = "PROVISION_INVALID"
	CatProofInvalid    = "PROVISION_PROOF_INVALID"
	CatChallenge       = "PROVISION_CHALLENGE_INVALID"
	CatKeysUnavailable = "PROVISION_KEYS_UNAVAILABLE"
	CatKeySetInvalid   = "PROVISION_KEYSET_INVALID"
	CatPinMismatch     = "PROVISION_KEY_PIN_MISMATCH"
	CatBusy            = "PROVISION_BUSY_CONNECTED"
	CatStoreFailed     = "PROVISION_STORE_FAILED"
)

// Error carries a category for the IPC layer.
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

// CategoryOf extracts the category, or "" for other errors.
func CategoryOf(err error) string {
	var pe *Error
	if errors.As(err, &pe) {
		return pe.Category
	}
	return ""
}

// Key is one published issuer public key (grant-keys wire shape).
type Key struct {
	KeyID     string `json:"key_id"`
	Kty       string `json:"kty"`
	Crv       string `json:"crv"`
	X         string `json:"x"`
	Y         string `json:"y"`
	NotBefore int64  `json:"not_before"`
	NotAfter  int64  `json:"not_after"`
	Status    string `json:"status"` // active | retired
}

// KeySet is the grant-keys response shape.
type KeySet struct {
	Issuer            string   `json:"issuer"`
	Audience          string   `json:"audience"`
	Keys              []Key    `json:"keys"`
	BlacklistedKeyIDs []string `json:"blacklisted_key_ids"`
}

// State is the persisted provisioned configuration. It contains no
// secret: public keys, device public key and identifiers only.
type State struct {
	Issuer        string   `json:"issuer"`
	Audience      string   `json:"audience"`
	DeviceID      string   `json:"device_id"`
	DeviceKeyID   string   `json:"device_key_id"`
	DeviceX       string   `json:"device_x"`
	DeviceY       string   `json:"device_y"`
	Keys          []Key    `json:"keys"`
	Blacklisted   []string `json:"blacklisted_key_ids,omitempty"`
	KeySetHash    string   `json:"keyset_hash"`
	UpdatedAtMs   int64    `json:"updated_at_ms"`
	KeysFetchedMs int64    `json:"keys_fetched_at_ms"`
}

// TrustedKeys converts the state to verifier keys.
func (s State) TrustedKeys() ([]grant.TrustedKey, error) {
	out := make([]grant.TrustedKey, 0, len(s.Keys))
	for _, k := range s.Keys {
		pub, err := parsePoint(k.X, k.Y)
		if err != nil {
			return nil, err
		}
		out = append(out, grant.TrustedKey{
			KeyID: k.KeyID, PublicKey: pub,
			NotBefore: k.NotBefore, NotAfter: k.NotAfter,
		})
	}
	return out, nil
}

// Verifier builds the Grant verifier for this state. Issuer and
// config_version are the pinned contract values, never provisioned.
func (s State) Verifier() (*grant.Verifier, error) {
	keys, err := s.TrustedKeys()
	if err != nil {
		return nil, err
	}
	return grant.NewVerifier(grant.Config{
		Issuer:        grant.PinnedIssuer,
		Keys:          keys,
		DeviceID:      s.DeviceID,
		DeviceKeyID:   s.DeviceKeyID,
		ConfigVersion: grant.PinnedConfigVersion,
	})
}

// Request is one provision attempt from the pipe client. It carries
// no issuer/key/path material by construction.
type Request struct {
	DeviceID       string `json:"deviceId"`
	DeviceKeyID    string `json:"deviceKeyId"`
	DeviceX        string `json:"devicePublicKeyX"`
	DeviceY        string `json:"devicePublicKeyY"`
	ChallengeID    string `json:"challengeId"`
	ChallengeNonce string `json:"challengeNonce"`
	IssuedAtMs     int64  `json:"issuedAtMs"`
	// ProofSignature is base64url raw r||s ES256 over ProofPayload.
	ProofSignature string `json:"proofSignature"`
}

// ProofPayload is the canonical device-proof bytes for provisioning.
// Field order is contract; the Kotlin client mirrors it exactly
// (provisionProofPayload in GrantModels.kt).
func ProofPayload(req Request) []byte {
	fields := [][2]string{
		{"v", "1"},
		{"purpose", "helper-provision"},
		{"platform", "windows"},
		{"audience", grant.PinnedAudience},
		{"device_id", req.DeviceID},
		{"device_key_id", req.DeviceKeyID},
		{"challenge_id", req.ChallengeID},
		{"challenge_nonce", req.ChallengeNonce},
		{"issued_at_ms", fmt.Sprint(req.IssuedAtMs)},
	}
	parts := make([]string, len(fields))
	for i, f := range fields {
		parts[i] = f[0] + "=" + f[1]
	}
	return []byte(strings.Join(parts, "\n"))
}

// Challenge is a one-time provision challenge.
type Challenge struct {
	ID          string `json:"challengeId"`
	Nonce       string `json:"challengeNonce"`
	ExpiresAtMs int64  `json:"expires_at_ms"`
	consumed    bool
}

// Status is the non-secret provisioning status reported to the client.
type Status struct {
	Provisioned   bool     `json:"provisioned"`
	DeviceID      string   `json:"deviceId,omitempty"`
	DeviceKeyID   string   `json:"deviceKeyId,omitempty"`
	Issuer        string   `json:"issuer,omitempty"`
	Audience      string   `json:"audience,omitempty"`
	KeyIDs        []string `json:"keyIds,omitempty"`
	Blacklisted   []string `json:"blacklistedKeyIds,omitempty"`
	KeySetHash    string   `json:"keySetHash,omitempty"`
	KeysStale     bool     `json:"keysStale,omitempty"`
	UpdatedAtMs   int64    `json:"updatedAtMs,omitempty"`
	KeysFetchedMs int64    `json:"keysFetchedAtMs,omitempty"`
}

// Fetcher retrieves the grant-keys document. Implementations must
// only ever return the document from the fixed origin.
type Fetcher interface {
	Fetch(ctx context.Context) (KeySet, error)
}

// HTTPFetcher fetches grant-keys over HTTPS from one fixed URL.
// Redirects to another host/scheme are refused; the body is capped.
type HTTPFetcher struct {
	URL    string
	Client *http.Client // nil => default with timeout
}

// ValidateKeysURL enforces the origin policy for an installer-set
// override: https on a FlyLink domain, or http on loopback only
// (isolated test backend). Anything else is refused at startup.
func ValidateKeysURL(raw string) error {
	u, err := url.Parse(raw)
	if err != nil || u.Host == "" || u.User != nil {
		return fmt.Errorf("invalid grant keys URL")
	}
	if u.Path != "/api/desktop/grant-keys" {
		return fmt.Errorf("grant keys URL path must be /api/desktop/grant-keys")
	}
	host := strings.ToLower(u.Hostname())
	switch u.Scheme {
	case "https":
		if host == "flinkvpn.com" || strings.HasSuffix(host, ".flinkvpn.com") ||
			host == "gccwebos.com" || strings.HasSuffix(host, ".gccwebos.com") {
			return nil
		}
		return fmt.Errorf("grant keys https host %q is not a FlyLink domain", host)
	case "http":
		if ip := net.ParseIP(host); ip != nil && ip.IsLoopback() || host == "localhost" {
			return nil
		}
		return fmt.Errorf("grant keys http is loopback-only (isolated tests)")
	default:
		return fmt.Errorf("grant keys URL scheme %q refused", u.Scheme)
	}
}

func (f HTTPFetcher) Fetch(ctx context.Context) (KeySet, error) {
	raw := f.URL
	if raw == "" {
		raw = DefaultKeysURL
	}
	if err := ValidateKeysURL(raw); err != nil {
		return KeySet{}, err
	}
	client := f.Client
	if client == nil {
		client = &http.Client{Timeout: 15 * time.Second}
	}
	// Clone so redirect policy is ours even with an injected client.
	c := *client
	origin, _ := url.Parse(raw)
	c.CheckRedirect = func(req *http.Request, via []*http.Request) error {
		if len(via) >= 3 || req.URL.Scheme != origin.Scheme ||
			!strings.EqualFold(req.URL.Host, origin.Host) {
			return fmt.Errorf("grant keys redirect refused")
		}
		return nil
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, raw, nil)
	if err != nil {
		return KeySet{}, err
	}
	req.Header.Set("Accept", "application/json")
	req.Header.Set("Cache-Control", "no-store")
	resp, err := c.Do(req)
	if err != nil {
		return KeySet{}, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return KeySet{}, fmt.Errorf("grant keys HTTP %d", resp.StatusCode)
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, 64<<10))
	if err != nil {
		return KeySet{}, err
	}
	var ks KeySet
	dec := json.NewDecoder(strings.NewReader(string(body)))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&ks); err != nil {
		return KeySet{}, fmt.Errorf("grant keys decode: %w", err)
	}
	return ks, nil
}

// Store persists State atomically (temp+rename, 0600) in the helper
// state dir, which only the service account may write in production.
type Store struct{ Path string }

func (s Store) Load() (State, bool, error) {
	data, err := os.ReadFile(s.Path)
	if errors.Is(err, os.ErrNotExist) {
		return State{}, false, nil
	}
	if err != nil {
		return State{}, false, err
	}
	var st State
	if err := json.Unmarshal(data, &st); err != nil {
		return State{}, false, err
	}
	return st, true, nil
}

func (s Store) Save(st State) error {
	data, err := json.Marshal(st)
	if err != nil {
		return err
	}
	dir := filepath.Dir(s.Path)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return err
	}
	tmp, err := os.CreateTemp(dir, ".provision-*")
	if err != nil {
		return err
	}
	name := tmp.Name()
	defer os.Remove(name)
	if err := tmp.Chmod(0o600); err != nil {
		tmp.Close()
		return err
	}
	if _, err := tmp.Write(data); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Sync(); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Close(); err != nil {
		return err
	}
	return os.Rename(name, s.Path)
}

var (
	idRe    = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$`)
	uuidRe  = regexp.MustCompile(`^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$`)
	hex64Re = regexp.MustCompile(`^[0-9a-f]{64}$`)
)

func parsePoint(xB64, yB64 string) (*ecdsa.PublicKey, error) {
	xb, err := base64.RawURLEncoding.DecodeString(xB64)
	if err != nil || len(xb) != 32 {
		return nil, fmt.Errorf("x coordinate invalid")
	}
	yb, err := base64.RawURLEncoding.DecodeString(yB64)
	if err != nil || len(yb) != 32 {
		return nil, fmt.Errorf("y coordinate invalid")
	}
	x := new(big.Int).SetBytes(xb)
	y := new(big.Int).SetBytes(yb)
	if !elliptic.P256().IsOnCurve(x, y) {
		return nil, fmt.Errorf("point not on P-256")
	}
	return &ecdsa.PublicKey{Curve: elliptic.P256(), X: x, Y: y}, nil
}

// ValidateKeySet checks a fetched set against the pinned contract
// values and shape rules. nowSec decides the active-key requirement.
func ValidateKeySet(ks KeySet, nowSec int64) error {
	if ks.Issuer != grant.PinnedIssuer {
		return reject(CatKeySetInvalid, "issuer "+ks.Issuer)
	}
	if ks.Audience != grant.PinnedAudience {
		return reject(CatKeySetInvalid, "audience "+ks.Audience)
	}
	if len(ks.Keys) == 0 || len(ks.Keys) > 8 {
		return reject(CatKeySetInvalid, "key count")
	}
	black := map[string]bool{}
	for _, id := range ks.BlacklistedKeyIDs {
		if !idRe.MatchString(id) {
			return reject(CatKeySetInvalid, "blacklisted id shape")
		}
		black[id] = true
	}
	seen := map[string]bool{}
	active := 0
	for _, k := range ks.Keys {
		if !idRe.MatchString(k.KeyID) || seen[k.KeyID] || black[k.KeyID] {
			return reject(CatKeySetInvalid, "key_id dup/blacklisted "+k.KeyID)
		}
		seen[k.KeyID] = true
		if k.Kty != "EC" || k.Crv != "P-256" {
			return reject(CatKeySetInvalid, "kty/crv "+k.KeyID)
		}
		if k.Status != "active" && k.Status != "retired" {
			return reject(CatKeySetInvalid, "status "+k.KeyID)
		}
		if k.NotBefore <= 0 || k.NotAfter <= k.NotBefore {
			return reject(CatKeySetInvalid, "validity window "+k.KeyID)
		}
		if _, err := parsePoint(k.X, k.Y); err != nil {
			return reject(CatKeySetInvalid, k.KeyID+": "+err.Error())
		}
		if k.Status == "active" && k.NotBefore <= nowSec && nowSec < k.NotAfter {
			active++
		}
	}
	if active == 0 {
		return reject(CatKeySetInvalid, "no active key in window")
	}
	return nil
}

// checkPinContinuity refuses a set that reuses a pinned key_id with a
// different public point. Blacklisting a pinned key is revocation
// and allowed (the key simply disappears from the trusted set).
func checkPinContinuity(prev State, ks KeySet) error {
	pinned := map[string]Key{}
	for _, k := range prev.Keys {
		pinned[k.KeyID] = k
	}
	for _, k := range ks.Keys {
		if old, ok := pinned[k.KeyID]; ok && (old.X != k.X || old.Y != k.Y) {
			return reject(CatPinMismatch, "key_id "+k.KeyID+" point changed")
		}
	}
	return nil
}

func keySetHash(ks KeySet) string {
	keys := append([]Key(nil), ks.Keys...)
	sort.Slice(keys, func(i, j int) bool { return keys[i].KeyID < keys[j].KeyID })
	var b strings.Builder
	b.WriteString(ks.Issuer + "|" + ks.Audience)
	for _, k := range keys {
		fmt.Fprintf(&b, "|%s:%s.%s:%d:%d:%s", k.KeyID, k.X, k.Y, k.NotBefore, k.NotAfter, k.Status)
	}
	black := append([]string(nil), ks.BlacklistedKeyIDs...)
	sort.Strings(black)
	b.WriteString("|black:" + strings.Join(black, ","))
	sum := sha256.Sum256([]byte(b.String()))
	return hex.EncodeToString(sum[:])
}

// Provisioner owns the provision challenge and current state, and
// applies a new state through OnApply (engine verifier swap). It is
// safe for concurrent use; provisioning is serialised.
type Provisioner struct {
	Store   Store
	Fetcher Fetcher
	// OnApply installs the state (build verifier, swap into engine).
	// Returning an error aborts provisioning before persistence, so
	// disk and memory never diverge. May be nil in tests.
	OnApply func(State) error
	Now     func() time.Time
	Log     func(string)

	mu        sync.Mutex
	state     State
	hasState  bool
	keysStale bool
	challenge *Challenge
}

// LoadPersisted restores state at startup and applies it. A corrupt
// or contract-violating file is an error: the helper must refuse
// honestly instead of silently dropping to unconfigured.
func (p *Provisioner) LoadPersisted() (bool, error) {
	p.mu.Lock()
	defer p.mu.Unlock()
	st, ok, err := p.Store.Load()
	if err != nil || !ok {
		return ok, err
	}
	ks := KeySet{Issuer: st.Issuer, Audience: st.Audience, Keys: st.Keys, BlacklistedKeyIDs: st.Blacklisted}
	// Persisted set may be past its active window after a long
	// shutdown; shape/pin rules still apply, active check uses the
	// fetch time so a restart alone does not brick provisioning.
	if err := ValidateKeySet(ks, st.KeysFetchedMs/1000); err != nil {
		return false, err
	}
	if st.DeviceID == "" || !hex64Re.MatchString(st.DeviceKeyID) {
		return false, reject(CatKeySetInvalid, "persisted device binding")
	}
	if p.OnApply != nil {
		if err := p.OnApply(st); err != nil {
			return false, err
		}
	}
	p.state, p.hasState = st, true
	return true, nil
}

func (p *Provisioner) now() time.Time {
	if p.Now != nil {
		return p.Now()
	}
	return time.Now()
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

// NewChallenge issues a one-time provision challenge (UUID + 32B
// nonce), replacing any previous unconsumed one.
func (p *Provisioner) NewChallenge() (Challenge, error) {
	id, err := randomUUID()
	if err != nil {
		return Challenge{}, err
	}
	var nonce [32]byte
	if _, err := rand.Read(nonce[:]); err != nil {
		return Challenge{}, err
	}
	c := &Challenge{
		ID:          id,
		Nonce:       base64.RawURLEncoding.EncodeToString(nonce[:]),
		ExpiresAtMs: p.now().Add(ChallengeTTLSec * time.Second).UnixMilli(),
	}
	p.mu.Lock()
	p.challenge = c
	p.mu.Unlock()
	return *c, nil
}

// Status reports the current provisioned state (no secrets).
func (p *Provisioner) Status() Status {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.statusLocked()
}

func (p *Provisioner) statusLocked() Status {
	if !p.hasState {
		return Status{Provisioned: false}
	}
	st := Status{
		Provisioned: true, DeviceID: p.state.DeviceID,
		DeviceKeyID: p.state.DeviceKeyID, Issuer: p.state.Issuer,
		Audience: p.state.Audience, KeySetHash: p.state.KeySetHash,
		KeysStale: p.keysStale, UpdatedAtMs: p.state.UpdatedAtMs,
		KeysFetchedMs: p.state.KeysFetchedMs,
		Blacklisted:   append([]string(nil), p.state.Blacklisted...),
	}
	for _, k := range p.state.Keys {
		st.KeyIDs = append(st.KeyIDs, k.KeyID)
	}
	sort.Strings(st.KeyIDs)
	return st
}

// Provision validates the device proof, refreshes the key set from
// the fixed origin (or falls back to the pinned set), persists and
// applies the new state. The challenge is consumed on any attempt
// that presents it, success or failure.
func (p *Provisioner) Provision(ctx context.Context, req Request) (Status, error) {
	p.mu.Lock()
	defer p.mu.Unlock()
	now := p.now()

	// Shape + device binding self-consistency.
	if !idRe.MatchString(req.DeviceID) || !hex64Re.MatchString(req.DeviceKeyID) ||
		!uuidRe.MatchString(req.ChallengeID) || req.ChallengeNonce == "" {
		return Status{}, reject(CatInvalid, "request shape")
	}
	devicePub, err := parsePoint(req.DeviceX, req.DeviceY)
	if err != nil {
		return Status{}, reject(CatInvalid, "device public key: "+err.Error())
	}
	sum := sha256.Sum256([]byte(req.DeviceX + "." + req.DeviceY))
	if hex.EncodeToString(sum[:]) != req.DeviceKeyID {
		return Status{}, reject(CatInvalid, "device_key_id != sha256(x.y)")
	}
	if delta := now.UnixMilli() - req.IssuedAtMs; delta > 5*60*1000 || delta < -5*60*1000 {
		return Status{}, reject(CatInvalid, "issued_at_ms outside window")
	}

	// One-time challenge (consumed either way).
	c := p.challenge
	if c == nil || c.consumed || c.ID != req.ChallengeID || c.Nonce != req.ChallengeNonce {
		return Status{}, reject(CatChallenge, "challenge mismatch")
	}
	c.consumed = true
	if now.UnixMilli() > c.ExpiresAtMs {
		return Status{}, reject(CatChallenge, "challenge expired")
	}

	// Device proof of possession.
	sig, err := base64.RawURLEncoding.DecodeString(req.ProofSignature)
	if err != nil || len(sig) != 64 {
		return Status{}, reject(CatProofInvalid, "signature shape")
	}
	r := new(big.Int).SetBytes(sig[:32])
	s := new(big.Int).SetBytes(sig[32:])
	digest := sha256.Sum256(ProofPayload(req))
	if !ecdsa.Verify(devicePub, digest[:], r, s) {
		return Status{}, reject(CatProofInvalid, "verify failed")
	}

	// Key set: helper-fetched, never client-supplied.
	ks, stale, err := p.fetchKeysLocked(ctx, now)
	if err != nil {
		return Status{}, err
	}

	next := State{
		Issuer: ks.Issuer, Audience: ks.Audience,
		DeviceID: req.DeviceID, DeviceKeyID: req.DeviceKeyID,
		DeviceX: req.DeviceX, DeviceY: req.DeviceY,
		// Deep-copy: the pinned set must never alias fetcher memory.
		Keys:        append([]Key(nil), ks.Keys...),
		Blacklisted: append([]string(nil), ks.BlacklistedKeyIDs...),
		KeySetHash:  keySetHash(ks), UpdatedAtMs: now.UnixMilli(),
		KeysFetchedMs: now.UnixMilli(),
	}
	if stale && p.hasState {
		next.KeysFetchedMs = p.state.KeysFetchedMs
	}

	// Apply first (engine may refuse while CONNECTED), then persist;
	// if persistence fails, re-apply the previous state so memory
	// and disk stay consistent.
	if p.OnApply != nil {
		if err := p.OnApply(next); err != nil {
			if CategoryOf(err) != "" {
				return Status{}, err
			}
			return Status{}, reject(CatBusy, err.Error())
		}
	}
	if err := p.Store.Save(next); err != nil {
		if p.OnApply != nil && p.hasState {
			_ = p.OnApply(p.state)
		}
		return Status{}, reject(CatStoreFailed, err.Error())
	}
	prevDevice := ""
	if p.hasState {
		prevDevice = p.state.DeviceID
	}
	p.state, p.hasState, p.keysStale = next, true, stale
	if p.Log != nil {
		p.Log(fmt.Sprintf("provisioned device=%s keys=%v stale=%v rebind=%v",
			next.DeviceID, statusKeyIDs(next), stale,
			prevDevice != "" && prevDevice != next.DeviceID))
	}
	return p.statusLocked(), nil
}

func statusKeyIDs(st State) []string {
	out := make([]string, 0, len(st.Keys))
	for _, k := range st.Keys {
		out = append(out, k.KeyID)
	}
	sort.Strings(out)
	return out
}

// fetchKeysLocked returns a validated set, or the pinned set with
// stale=true when the fetch fails and a pinned set exists.
func (p *Provisioner) fetchKeysLocked(ctx context.Context, now time.Time) (KeySet, bool, error) {
	if p.Fetcher != nil {
		ks, err := p.Fetcher.Fetch(ctx)
		if err == nil {
			if verr := ValidateKeySet(ks, now.Unix()); verr != nil {
				// A fetched-but-invalid set is never silently
				// replaced by the pinned one: it signals contract
				// drift or a compromised origin; fail closed.
				return KeySet{}, false, verr
			}
			if p.hasState {
				if perr := checkPinContinuity(p.state, ks); perr != nil {
					return KeySet{}, false, perr
				}
			}
			return ks, false, nil
		}
		if p.Log != nil {
			p.Log(fmt.Sprintf("grant-keys fetch failed (%v); pinned set fallback=%v", err, p.hasState))
		}
	}
	if p.hasState {
		return KeySet{
			Issuer: p.state.Issuer, Audience: p.state.Audience,
			Keys:              append([]Key(nil), p.state.Keys...),
			BlacklistedKeyIDs: append([]string(nil), p.state.Blacklisted...),
		}, true, nil
	}
	return KeySet{}, false, reject(CatKeysUnavailable,
		"grant-keys fetch failed and no pinned key set")
}
