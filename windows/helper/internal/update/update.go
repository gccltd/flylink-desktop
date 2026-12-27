// Package update is the silent-update half of the engine service
// (Yi 2026-12-24): the privileged service is the updater, so the
// GUI capsule needs no UAC prompt. The pipe only ever carries a
// version number (helper.update); the release origin, asset
// selection, download directory, signature pin and msiexec
// arguments are all fixed here and never client-supplied.
//
// Flow: resolve the requested version's .msi asset, website
// manifest first (https://flinkvpn.com/version.json, reachable
// where api.github.com is not) and GitHub latest release as
// fallback -> version must equal the requested version ->
// download the .msi asset -> SHA-256 must match the manifest /
// release digest -> Authenticode must be Valid or the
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
	// WebsiteManifest is the official-site update manifest
	// (schemaVersion 1), tried before GitHub: direct GitHub API
	// access is unreliable for many users, the website is not.
	WebsiteManifest = "https://flinkvpn.com/version.json"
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
	// StartedAtMs is when the current active state began
	// (unix ms). It is what lets a later service process tell
	// a live install from a wedged one: without it an
	// "installing" status file left by a killed watchdog, a
	// power cut or a hung msiexec blocked every future silent
	// update forever (Start idempotently returned it and the
	// GUI never fell back to the passive installer).
	StartedAtMs int64 `json:"startedAtMs,omitempty"`
	UpdatedAtMs int64 `json:"updatedAtMs,omitempty"`
}

// Active-state timeouts. Installing is the load-bearing one:
// a quiet MSI install that has not finished in 30 minutes is
// wedged (watchdog killed, power lost, msiexec hung), and the
// status must decay to failed so a later update can proceed
// instead of idempotently returning "installing" forever.
// The watchdog deliberately does NOT heartbeat-refresh the
// start time: a heartbeat would prove only that the watchdog
// process lives, not that msiexec is making progress, and a
// hung msiexec would then block updates forever again. If a
// genuinely still-running msiexec outlives the timeout, the
// Windows Installer mutex makes any concurrent install fail
// fast (1618) rather than double-install, and the watchdog's
// final write is version-guarded (see update_wire.go).
const (
	DownloadingTimeout = 35 * time.Minute
	VerifyingTimeout   = 5 * time.Minute
	InstallingTimeout  = 30 * time.Minute
)

func activeTimeout(state string) (time.Duration, bool) {
	switch state {
	case "downloading":
		return DownloadingTimeout, true
	case "verifying":
		return VerifyingTimeout, true
	case "installing":
		return InstallingTimeout, true
	}
	return 0, false
}

// normalizeStatus decays a stale active state to failed.
// fallbackStart supplies the start time for legacy status
// files written before StartedAtMs existed (the file mtime);
// a zero fallback with no recorded start cannot prove
// staleness, so the state is left alone. A start time in the
// future (clock moved backwards) is clamped to now rather
// than treated as stale: killing a live install's status on
// a clock jump would invite a concurrent second install.
func normalizeStatus(st Status, fallbackStart, now time.Time) Status {
	timeout, active := activeTimeout(st.State)
	if !active {
		return st
	}
	startMs := st.StartedAtMs
	if startMs <= 0 && !fallbackStart.IsZero() {
		startMs = fallbackStart.UnixMilli()
		st.StartedAtMs = startMs
	}
	if startMs <= 0 {
		return st
	}
	start := time.UnixMilli(startMs)
	if start.After(now) {
		start = now
	}
	if now.Sub(start) <= timeout {
		return st
	}
	code := "UPDATE_INSTALL_TIMEOUT"
	switch st.State {
	case "downloading":
		code = "UPDATE_DOWNLOAD_TIMEOUT"
	case "verifying":
		code = "UPDATE_VERIFY_TIMEOUT"
	}
	return Status{State: "failed", Version: st.Version,
		Percent: -1, Error: code,
		StartedAtMs: startMs, UpdatedAtMs: now.UnixMilli()}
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
	// WebsiteManifestURL overrides WebsiteManifest (tests only).
	WebsiteManifestURL string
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
	if d.WebsiteManifestURL == "" {
		d.WebsiteManifestURL = WebsiteManifest
	}
	return &Service{deps: d, status: Status{State: "idle", Percent: -1}}
}

func (s *Service) statusFilePath() string {
	return filepath.Join(s.deps.Dir, "update-status.json")
}

// MarkerPath is the service-owned reconnect marker. The GUI
// cannot delete it (the update dir ACL admits only SYSTEM),
// so clearing goes through ClearReconnectMarker over IPC.
func (s *Service) MarkerPath() string {
	return filepath.Join(s.deps.Dir, "update-reconnect")
}

// ClearReconnectMarker deletes the service reconnect marker.
// The GUI calls it (helper.clearReconnectMarker) once the
// tunnel is confirmed back, when the user deliberately
// disconnects, and before a passive install that must not
// auto-connect. A missing marker is success; any other
// failure is returned, never swallowed, so the caller can
// fall back to its local consumed-marker record and retry.
func (s *Service) ClearReconnectMarker() error {
	err := os.Remove(s.MarkerPath())
	if err == nil || os.IsNotExist(err) {
		return nil
	}
	return fmt.Errorf("UPDATE_MARKER_CLEAR_FAILED: %w", err)
}

func (s *Service) writeStatusFile(st Status) error {
	if err := os.MkdirAll(s.deps.Dir, 0o755); err != nil {
		return err
	}
	b, err := json.Marshal(st)
	if err != nil {
		return err
	}
	return os.WriteFile(s.statusFilePath(), b, 0o644)
}

func (s *Service) Status() Status {
	s.mu.Lock()
	defer s.mu.Unlock()
	now := time.Now()
	st := normalizeStatus(s.status, time.Time{}, now)
	if st.State != s.status.State {
		// In-memory active state wedged past its timeout
		// (e.g. installing whose watchdog never reported):
		// decay it so Start can proceed, and persist so a
		// restarted service reads the same verdict.
		s.status = st
		_ = s.writeStatusFile(st)
	}
	// The watchdog writes its outcome to a file because the
	// service process is restarted by the MSI mid-install; a
	// fresh service reads done/failed from there.
	if st.State == "idle" || st.State == "installing" {
		if b, err := os.ReadFile(s.statusFilePath()); err == nil {
			var file Status
			if json.Unmarshal(b, &file) == nil && file.State != "" {
				var mtime time.Time
				if info, err := os.Stat(s.statusFilePath()); err == nil {
					mtime = info.ModTime()
				}
				file = normalizeStatus(file, mtime, now)
				if file.State == "failed" &&
					file.Error == "UPDATE_INSTALL_TIMEOUT" {
					// Persist the decay: the stale
					// "installing" file must not
					// resurrect on the next read or
					// restart, and the GUI poll must
					// see failed (passive fallback),
					// not installing forever.
					_ = s.writeStatusFile(file)
					if s.status.State == "installing" {
						s.status = file
					}
				}
				return file
			}
		}
	}
	return st
}

func (s *Service) set(st Status) {
	s.mu.Lock()
	now := time.Now()
	if st.StartedAtMs <= 0 {
		if _, active := activeTimeout(st.State); active &&
			s.status.State == st.State &&
			s.status.Version == st.Version &&
			s.status.StartedAtMs > 0 {
			// Progress updates within one active state
			// keep the original start, or the timeout
			// would never fire.
			st.StartedAtMs = s.status.StartedAtMs
		} else if _, active := activeTimeout(st.State); active {
			st.StartedAtMs = now.UnixMilli()
		}
	}
	st.UpdatedAtMs = now.UnixMilli()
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
	// A watchdog install survives the service restart the MSI
	// causes: the status file still says installing while this
	// fresh process reads idle. Starting a second update then
	// would race the running msiexec (update loop / double
	// install), so the file state is idempotent too.
	// Status() decays a stale active state (wedged install
	// past InstallingTimeout, legacy file judged by mtime)
	// to failed, so only a genuinely live update is
	// idempotent here; a stale one no longer blocks forever.
	if st := s.Status(); st.State == "downloading" ||
		st.State == "verifying" || st.State == "installing" {
		return st, nil
	}
	s.mu.Lock()
	if _, active := activeTimeout(s.status.State); active {
		st := normalizeStatus(s.status, time.Time{}, time.Now())
		if _, stillActive := activeTimeout(st.State); stillActive {
			s.mu.Unlock()
			return st, nil // already running: idempotent
		}
		s.status = st
	}
	now := time.Now().UnixMilli()
	s.status = Status{State: "downloading", Version: version,
		Percent: 0, StartedAtMs: now, UpdatedAtMs: now}
	s.mu.Unlock()
	go s.run(version)
	return s.Status(), nil
}

func (s *Service) fail(version string, err error) {
	st := Status{State: "failed", Version: version, Percent: -1,
		Error: err.Error(), UpdatedAtMs: time.Now().UnixMilli()}
	s.mu.Lock()
	if s.status.Version == version {
		st.StartedAtMs = s.status.StartedAtMs
	}
	s.mu.Unlock()
	s.set(st)
	// Persist the outcome: after a service restart the status
	// file is the only record, and a stale "installing" file
	// (spawn-watchdog failure) would otherwise read as an
	// install that never finishes.
	_ = s.writeStatusFile(st)
}

// ReconnectMarkerContent is the marker format the GUI parses:
// target version + unix-ms written (freshness window enforced
// GUI-side; an undated marker could misconnect weeks later).
func ReconnectMarkerContent(version string, now time.Time) string {
	return fmt.Sprintf("%s\n%d\n", version, now.UnixMilli())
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
	// Not connected: clear any stale marker from an earlier
	// cycle so this update can never misconnect a user who
	// deliberately disconnected.
	if err := os.MkdirAll(s.deps.Dir, 0o755); err != nil {
		s.fail(version, fmt.Errorf("UPDATE_MARKER_WRITE_FAILED"))
		return
	}
	// Marker handling is fail-closed and happens before the
	// tunnel stops: if the reconnect marker cannot be
	// written we must not drop a live tunnel with no restore
	// record, and if a stale marker cannot be cleared we
	// must not install over a user who deliberately
	// disconnected and then auto-connect them afterwards.
	if s.deps.WasConnected != nil && s.deps.WasConnected() {
		if err := os.WriteFile(s.MarkerPath(),
			[]byte(ReconnectMarkerContent(version, time.Now())),
			0o644); err != nil {
			s.fail(version,
				fmt.Errorf("UPDATE_MARKER_WRITE_FAILED"))
			return
		}
	} else if err := s.ClearReconnectMarker(); err != nil {
		s.fail(version, err)
		return
	}
	if s.deps.StopTunnel != nil {
		s.deps.StopTunnel()
	}
	installing := Status{State: "installing", Version: version,
		Percent: -1, StartedAtMs: time.Now().UnixMilli(),
		UpdatedAtMs: time.Now().UnixMilli()}
	// Written before spawning the watchdog: the MSI restarts
	// this service mid-install, and the restarted process
	// must read "installing" (fresh, timestamped) rather
	// than idle, or the GUI would fall back to a passive
	// install racing the running msiexec. A spawn failure
	// overwrites this with failed via fail(); a wedged
	// install decays via InstallingTimeout.
	_ = s.writeStatusFile(installing)
	s.set(installing)
	if s.deps.SpawnWatchdog == nil {
		s.fail(version, fmt.Errorf("UPDATE_NOT_CONFIGURED"))
		return
	}
	if err := s.deps.SpawnWatchdog(msi, s.deps.GuiPath, s.deps.Dir); err != nil {
		s.fail(version, err)
	}
}

// assetInfo is the resolved .msi to download, from either the
// website manifest or the GitHub release. Sha256 is mandatory:
// the digest check below and the Authenticode pin in run() are
// unchanged whichever source supplied the asset.
type assetInfo struct {
	Name   string
	URL    string
	Sha256 string
	Size   int64
}

var sha256Re = regexp.MustCompile(`^[0-9a-fA-F]{64}$`)

// metadataTimeout bounds each metadata fetch (website, then
// GitHub); the asset download itself keeps the client timeout.
const metadataTimeout = 10 * time.Second

func (s *Service) fetchJSON(url string, out any) error {
	ctx, cancel := context.WithTimeout(context.Background(),
		metadataTimeout)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, url, nil)
	if err != nil {
		return err
	}
	req.Header.Set("User-Agent", "FlinkVPN-Engine")
	resp, err := s.deps.HTTP.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		return fmt.Errorf("UPDATE_METADATA_HTTP_%d", resp.StatusCode)
	}
	return json.NewDecoder(io.LimitReader(resp.Body, 1<<20)).Decode(out)
}

// websiteAsset resolves the .msi from the official-site
// manifest. Any schema/version/digest problem is an error so
// the caller falls back to GitHub; a manifest for a different
// version never installs.
func (s *Service) websiteAsset(version string) (assetInfo, error) {
	var man struct {
		SchemaVersion int    `json:"schemaVersion"`
		Product       string `json:"product"`
		Version       string `json:"version"`
		Assets        struct {
			Windows *struct {
				Name   string `json:"name"`
				URL    string `json:"url"`
				Sha256 string `json:"sha256"`
				Size   int64  `json:"size"`
			} `json:"windows"`
		} `json:"assets"`
	}
	if err := s.fetchJSON(s.deps.WebsiteManifestURL, &man); err != nil {
		return assetInfo{}, err
	}
	if man.SchemaVersion != 1 || man.Product != "flinkvpn-desktop" {
		return assetInfo{}, fmt.Errorf("UPDATE_MANIFEST_SCHEMA")
	}
	if strings.TrimPrefix(man.Version, "v") != version {
		return assetInfo{}, fmt.Errorf("UPDATE_VERSION_MISMATCH")
	}
	w := man.Assets.Windows
	if w == nil || w.URL == "" ||
		!strings.HasSuffix(strings.ToLower(w.Name), ".msi") {
		return assetInfo{}, fmt.Errorf("UPDATE_ASSET_MISSING")
	}
	if !sha256Re.MatchString(w.Sha256) {
		return assetInfo{}, fmt.Errorf("UPDATE_DIGEST_MISSING")
	}
	return assetInfo{Name: w.Name, URL: w.URL,
		Sha256: strings.ToLower(w.Sha256), Size: w.Size}, nil
}

// githubAsset is the original GitHub-latest resolution, kept as
// the fallback when the website manifest cannot be used.
func (s *Service) githubAsset(version string) (assetInfo, error) {
	var rel struct {
		TagName string `json:"tag_name"`
		Assets  []struct {
			Name   string `json:"name"`
			URL    string `json:"browser_download_url"`
			Digest string `json:"digest"`
			Size   int64  `json:"size"`
		} `json:"assets"`
	}
	if err := s.fetchJSON(s.deps.ReleaseAPIURL, &rel); err != nil {
		return assetInfo{}, err
	}
	if strings.TrimPrefix(rel.TagName, "v") != version {
		return assetInfo{}, fmt.Errorf("UPDATE_VERSION_MISMATCH")
	}
	for _, a := range rel.Assets {
		if !strings.HasSuffix(strings.ToLower(a.Name), ".msi") {
			continue
		}
		if a.URL == "" {
			return assetInfo{}, fmt.Errorf("UPDATE_ASSET_MISSING")
		}
		want := strings.TrimPrefix(a.Digest, "sha256:")
		if !sha256Re.MatchString(want) {
			return assetInfo{}, fmt.Errorf("UPDATE_DIGEST_MISSING")
		}
		return assetInfo{Name: a.Name, URL: a.URL,
			Sha256: strings.ToLower(want), Size: a.Size}, nil
	}
	return assetInfo{}, fmt.Errorf("UPDATE_ASSET_MISSING")
}

// download tries the website asset first and the GitHub asset
// second, for resolution and for the download+digest check
// alike: either source alone can carry the update, and both
// pass the same SHA-256 + Authenticode verification, so the
// fallback never weakens the chain.
func (s *Service) download(version string) (string, error) {
	asset, webErr := s.websiteAsset(version)
	if webErr == nil {
		path, err := s.downloadAsset(version, asset)
		if err == nil {
			return path, nil
		}
		webErr = err
	}
	asset, ghErr := s.githubAsset(version)
	if ghErr == nil {
		path, err := s.downloadAsset(version, asset)
		if err == nil {
			return path, nil
		}
		ghErr = err
	}
	return "", fmt.Errorf("UPDATE_FAILED website=%v github=%v",
		webErr, ghErr)
}

func (s *Service) downloadAsset(version string,
	asset assetInfo) (string, error) {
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
	if hex.EncodeToString(h.Sum(nil)) != asset.Sha256 {
		_ = os.Remove(target)
		return "", fmt.Errorf("UPDATE_DIGEST_MISMATCH")
	}
	return target, nil
}
