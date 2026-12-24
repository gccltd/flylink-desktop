// Package update is the silent-update half of the engine service
// (Yi 2026-12-24): the privileged service is the updater, so the
// GUI capsule needs no UAC prompt. The pipe only ever carries a
// version number (helper.update); the release origin, asset
// selection, download directory, signature pin and msiexec
// arguments are all fixed here and never client-supplied.
//
// Flow: fetch GitHub latest release -> tag must equal the
// requested version -> download the .msi asset -> SHA-256 must
// match the release digest -> Authenticode must be Valid or the
// pinned self-signed thumbprint -> stop tunnel (marker written
// first so the relaunched GUI reconnects) -> detached watchdog
// copy runs msiexec /quiet (the service binary itself is
// replaced and restarted by the MSI, so the installer must be
// driven by a copy outside the install dir) -> watchdog
// relaunches the GUI as the interactive user on success AND on
// failure (rollback = old GUI back in front, marker kept so it
// reconnects the tunnel).
package update

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"
)

const (
	ReleaseAPI = "https://api.github.com/repos/gccltd/flylink-desktop/releases/latest"
	// Pinned self-signed signer (public fingerprint, same pin as
	// the GUI UpdateChecker / Compose shell).
	TrustedThumbprint = "DD8FF7A83D71D59C9BB393DF0596D550AF157BFB"
)

var versionRe = regexp.MustCompile(`^\d+\.\d+\.\d+$`)

func ValidVersion(v string) bool { return versionRe.MatchString(v) }

// Newer reports a > b for dotted numeric versions.
func Newer(a, b string) bool {
	pa, pb := strings.Split(a, "."), strings.Split(b, ".")
	for i := 0; i < 3; i++ {
		na, _ := strconv.Atoi(pa[i])
		nb, _ := strconv.Atoi(pb[i])
		if na != nb {
			return na > nb
		}
	}
	return false
}

type Status struct {
	State   string `json:"state"` // idle|downloading|verifying|installing|done|failed
	Version string `json:"version,omitempty"`
	Percent int    `json:"percent"`
	Error   string `json:"error,omitempty"`
}

type Deps struct {
	CurrentVersion string
	// Dir is the service-owned update dir (ProgramData).
	Dir string
	// GuiPath is the installed FlyLink.exe to relaunch.
	GuiPath string
	// WasConnected / StopTunnel bracket the tunnel around install.
	WasConnected func() bool
	StopTunnel   func()
	// VerifySignature checks Authenticode of the downloaded MSI.
	VerifySignature func(path string) error
	// SpawnWatchdog starts the detached installer copy.
	SpawnWatchdog func(msiPath, guiPath, dir string) error
	HTTP          *http.Client
	ReleaseAPIURL string // tests only
}

type Service struct {
	deps   Deps
	mu     sync.Mutex
	status Status
}

func New(d Deps) *Service {
	if d.HTTP == nil {
		d.HTTP = &http.Client{Timeout: 30 * time.Minute}
	}
	if d.ReleaseAPIURL == "" {
		d.ReleaseAPIURL = ReleaseAPI
	}
	return &Service{deps: d, status: Status{State: "idle", Percent: -1}}
}

func (s *Service) Status() Status {
	s.mu.Lock()
	defer s.mu.Unlock()
	st := s.status
	// The watchdog writes its outcome to a file because the
	// service process is restarted by the MSI mid-install; a
	// fresh service reads done/failed from there.
	if st.State == "idle" || st.State == "installing" {
		if b, err := os.ReadFile(filepath.Join(s.deps.Dir, "update-status.json")); err == nil {
			var file Status
			if json.Unmarshal(b, &file) == nil && file.State != "" {
				return file
			}
		}
	}
	return st
}

func (s *Service) set(st Status) {
	s.mu.Lock()
	s.status = st
	s.mu.Unlock()
}

// Start begins an async silent update to version. Only a strictly
// newer, well-formed version is accepted.
func (s *Service) Start(version string) (Status, error) {
	if !ValidVersion(version) {
		return Status{}, fmt.Errorf("UPDATE_VERSION_INVALID")
	}
	if s.deps.CurrentVersion != "" && ValidVersion(s.deps.CurrentVersion) &&
		!Newer(version, s.deps.CurrentVersion) {
		return Status{}, fmt.Errorf("UPDATE_NOT_NEWER")
	}
	s.mu.Lock()
	if s.status.State == "downloading" || s.status.State == "verifying" ||
		s.status.State == "installing" {
		st := s.status
		s.mu.Unlock()
		return st, nil // already running: idempotent
	}
	s.status = Status{State: "downloading", Version: version, Percent: 0}
	s.mu.Unlock()
	go s.run(version)
	return s.Status(), nil
}

func (s *Service) fail(version string, err error) {
	s.set(Status{State: "failed", Version: version, Percent: -1,
		Error: err.Error()})
}

func (s *Service) run(version string) {
	msi, err := s.download(version)
	if err != nil {
		s.fail(version, err)
		return
	}
	s.set(Status{State: "verifying", Version: version, Percent: -1})
	if s.deps.VerifySignature != nil {
		if err := s.deps.VerifySignature(msi); err != nil {
			_ = os.Remove(msi)
			s.fail(version, err)
			return
		}
	}
	// Tunnel down before files move; marker first so the
	// relaunched GUI reconnects (also on install failure).
	if s.deps.WasConnected != nil && s.deps.WasConnected() {
		_ = os.MkdirAll(s.deps.Dir, 0o755)
		_ = os.WriteFile(filepath.Join(s.deps.Dir, "update-reconnect"),
			[]byte(version), 0o644)
	}
	if s.deps.StopTunnel != nil {
		s.deps.StopTunnel()
	}
	s.set(Status{State: "installing", Version: version, Percent: -1})
	_ = os.WriteFile(filepath.Join(s.deps.Dir, "update-status.json"),
		[]byte(fmt.Sprintf(`{"state":"installing","version":%q,"percent":-1}`, version)), 0o644)
	if s.deps.SpawnWatchdog == nil {
		s.fail(version, fmt.Errorf("UPDATE_NOT_CONFIGURED"))
		return
	}
	if err := s.deps.SpawnWatchdog(msi, s.deps.GuiPath, s.deps.Dir); err != nil {
		s.fail(version, err)
	}
}

func (s *Service) download(version string) (string, error) {
	ctx := context.Background()
	req, _ := http.NewRequestWithContext(ctx, http.MethodGet, s.deps.ReleaseAPIURL, nil)
	req.Header.Set("User-Agent", "FlinkVPN-Engine")
	resp, err := s.deps.HTTP.Do(req)
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		return "", fmt.Errorf("UPDATE_RELEASE_HTTP_%d", resp.StatusCode)
	}
	var rel struct {
		TagName string `json:"tag_name"`
		Assets  []struct {
			Name   string `json:"name"`
			URL    string `json:"browser_download_url"`
			Digest string `json:"digest"`
			Size   int64  `json:"size"`
		} `json:"assets"`
	}
	if err := json.NewDecoder(resp.Body).Decode(&rel); err != nil {
		return "", err
	}
	if strings.TrimPrefix(rel.TagName, "v") != version {
		return "", fmt.Errorf("UPDATE_VERSION_MISMATCH")
	}
	var asset *struct {
		Name   string `json:"name"`
		URL    string `json:"browser_download_url"`
		Digest string `json:"digest"`
		Size   int64  `json:"size"`
	}
	for i := range rel.Assets {
		if strings.HasSuffix(strings.ToLower(rel.Assets[i].Name), ".msi") {
			asset = &rel.Assets[i]
			break
		}
	}
	if asset == nil || asset.URL == "" {
		return "", fmt.Errorf("UPDATE_ASSET_MISSING")
	}
	want := strings.TrimPrefix(asset.Digest, "sha256:")
	if len(want) != 64 {
		return "", fmt.Errorf("UPDATE_DIGEST_MISSING")
	}
	if err := os.MkdirAll(s.deps.Dir, 0o755); err != nil {
		return "", err
	}
	target := filepath.Join(s.deps.Dir, "FlinkVPN-"+version+".msi")
	dl, err := s.deps.HTTP.Get(asset.URL)
	if err != nil {
		return "", err
	}
	defer dl.Body.Close()
	if dl.StatusCode != 200 {
		return "", fmt.Errorf("UPDATE_DOWNLOAD_HTTP_%d", dl.StatusCode)
	}
	f, err := os.Create(target)
	if err != nil {
		return "", err
	}
	h := sha256.New()
	buf := make([]byte, 81920)
	var done int64
	for {
		n, rerr := dl.Body.Read(buf)
		if n > 0 {
			if _, werr := f.Write(buf[:n]); werr != nil {
				f.Close()
				return "", werr
			}
			h.Write(buf[:n])
			done += int64(n)
			if asset.Size > 0 {
				s.set(Status{State: "downloading", Version: version,
					Percent: int(done * 100 / asset.Size)})
			}
		}
		if rerr == io.EOF {
			break
		}
		if rerr != nil {
			f.Close()
			return "", rerr
		}
	}
	if err := f.Close(); err != nil {
		return "", err
	}
	if hex.EncodeToString(h.Sum(nil)) != strings.ToLower(want) {
		_ = os.Remove(target)
		return "", fmt.Errorf("UPDATE_DIGEST_MISMATCH")
	}
	return target, nil
}
