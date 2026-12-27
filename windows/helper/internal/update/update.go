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
	"crypto/rand"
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
	// Generation identifies one update run (monotonic,
	// time-seeded so it also orders across service
	// restarts). It is the guard that stops a decayed /
	// superseded run -- or a watchdog that outlived its
	// installing window -- from writing status, deleting
	// the MSI, or stopping the tunnel over a newer cycle,
	// including a newer cycle for the same version.
	Generation int64 `json:"generation,omitempty"`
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
// PerSourceDownloadTimeout bounds one source's asset
// download. The run tries two sources sequentially
// (website, then GitHub), each preceded by a metadata fetch
// bounded by metadataTimeout, so the worst legitimate
// downloading phase is 2*(metadata+download) ~= 60m20s.
// DownloadingTimeout must exceed that or a slow-but-legal
// dual-source download decays mid-flight: the GUI then
// falls back to a passive install while the service run
// later installs too (msiexec collision). Decay also
// cancels the run context and invalidates its generation
// (see Status), so even a decayed run can no longer touch
// status, marker, tunnel or MSI files. The GUI silent
// deadline (70m) exceeds DownloadingTimeout for the same
// reason: it must never passive-fallback while a legal
// service download may still be running.
const PerSourceDownloadTimeout = 30 * time.Minute

const (
	DownloadingTimeout = 65 * time.Minute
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
		// Clamp in the returned status itself (callers
		// persist it): a read-only clamp re-clamped on
		// every read, so a future timestamp never aged
		// and a wedged install could block updates for
		// as long as the clock stayed behind.
		start = now
		st.StartedAtMs = now.UnixMilli()
		startMs = st.StartedAtMs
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
		StartedAtMs: startMs, UpdatedAtMs: now.UnixMilli(),
		Generation: st.Generation}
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
	// StopTunnelForUpdate, when set, atomically (under the
	// engine manager lock) samples whether the tunnel is
	// connected, runs beforeStop with that verdict (marker
	// write/clear; an error aborts with the tunnel
	// untouched), then stops the tunnel. Sampling and
	// stopping as separate calls raced: a tunnel started
	// between the sample and the stop was torn down with
	// no reconnect marker, and a deliberate disconnect in
	// the same window left a due marker behind.
	StopTunnelForUpdate func(beforeStop func(wasConnected bool) error) error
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
	// gen is the current run generation; cancel aborts its
	// download. Decaying a wedged downloading/verifying
	// state cancels the run and bumps gen, so the old
	// goroutine's every later side effect (status, marker,
	// tunnel stop, MSI file) is generation-guarded off.
	gen    int64
	cancel context.CancelFunc
	// markerMu serializes every service reconnect-marker
	// read/write/clear in this process. Without it the
	// identity clear's read-check-delete could delete a
	// newer cycle's marker written between the check and
	// the remove, and a clear could interleave a write.
	// Lock order: engine manager lock -> markerMu (both
	// StopForUpdate's prepareMarker and StopDeliberate's
	// clear run under the manager lock); nothing takes
	// markerMu and then the manager lock or s.mu.
	markerMu sync.Mutex
}

func New(d Deps) *Service {
	if d.HTTP == nil {
		d.HTTP = &http.Client{Timeout: PerSourceDownloadTimeout}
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
	s.markerMu.Lock()
	defer s.markerMu.Unlock()
	return s.clearReconnectMarkerLocked()
}

func (s *Service) clearReconnectMarkerLocked() error {
	err := os.Remove(s.MarkerPath())
	if err == nil || os.IsNotExist(err) {
		return nil
	}
	return fmt.Errorf("UPDATE_MARKER_CLEAR_FAILED: %w", err)
}

// writeReconnectMarker atomically replaces the service marker
// (temp file + sync + rename, under markerMu). The old plain
// os.WriteFile truncated in place: a GUI read mid-write saw a
// torn marker whose identity matched neither the consumed
// record nor the pending-clear record, so the identity checks
// that are supposed to protect a newer cycle's marker compared
// against garbage. Readers now see the old marker or the new
// one, never a half-written mix.
func (s *Service) writeReconnectMarker(version string) error {
	s.markerMu.Lock()
	defer s.markerMu.Unlock()
	dir := s.deps.Dir
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return fmt.Errorf("UPDATE_MARKER_WRITE_FAILED: %w", err)
	}
	tmp, err := os.CreateTemp(dir, "update-reconnect-*.tmp")
	if err != nil {
		return fmt.Errorf("UPDATE_MARKER_WRITE_FAILED: %w", err)
	}
	tmpName := tmp.Name()
	defer os.Remove(tmpName)
	if _, err := tmp.Write([]byte(ReconnectMarkerContent(
		version, time.Now()))); err != nil {
		tmp.Close()
		return fmt.Errorf("UPDATE_MARKER_WRITE_FAILED: %w", err)
	}
	if err := tmp.Sync(); err != nil {
		tmp.Close()
		return fmt.Errorf("UPDATE_MARKER_WRITE_FAILED: %w", err)
	}
	if err := tmp.Close(); err != nil {
		return fmt.Errorf("UPDATE_MARKER_WRITE_FAILED: %w", err)
	}
	if err := os.Rename(tmpName, s.MarkerPath()); err != nil {
		return fmt.Errorf("UPDATE_MARKER_WRITE_FAILED: %w", err)
	}
	return nil
}

// ClearReconnectMarkerIf deletes the service marker only
// when it is still the exact instance the GUI consumed
// (version + written-at). A pending-clear retry must never
// delete a newer update cycle's marker that appeared after
// the failure being retried. Returns cleared=false (no
// error) when the marker is a different instance: the
// caller's pending record is done, the new marker stays.
func (s *Service) ClearReconnectMarkerIf(version string,
	writtenAtMs int64) (bool, error) {
	// Read-check-delete under markerMu, mutually exclusive
	// with writeReconnectMarker: a newer cycle's marker can
	// no longer land between the identity check and the
	// remove and be deleted by this stale retry.
	s.markerMu.Lock()
	defer s.markerMu.Unlock()
	b, err := os.ReadFile(s.MarkerPath())
	if os.IsNotExist(err) {
		return true, nil
	}
	if err != nil {
		return false, fmt.Errorf("UPDATE_MARKER_CLEAR_FAILED: %w", err)
	}
	lines := strings.Split(strings.TrimSpace(string(b)), "\n")
	if len(lines) < 2 ||
		strings.TrimSpace(lines[0]) != version {
		return false, nil
	}
	ms, perr := strconv.ParseInt(strings.TrimSpace(lines[1]), 10, 64)
	if perr != nil || ms != writtenAtMs {
		return false, nil
	}
	if err := s.clearReconnectMarkerLocked(); err != nil {
		return false, err
	}
	return true, nil
}

// --- status file: atomic writes under a cross-process lock ---
// The service and the detached watchdog both write
// update-status.json, and the watchdog's read-check-write
// guard was racy: a newer cycle could start between its
// read and its write and be clobbered (same-version cycles
// were not distinguished at all). All writers now take an
// O_EXCL lock file and rename a temp file over the status,
// so readers never see a torn file and guard+write is one
// atomic step. The holder heartbeats the lock file's mtime
// while it holds it, and a lock is stolen only after 5s
// without a heartbeat (holder died mid-write; the critical
// section itself is milliseconds). Stealing purely on lock
// age, as before, could take the lock from a live but slow
// holder (disk stall inside the rename) and let two writers
// interleave guard+write. Unlock removes the lock only when
// it still carries this holder's token, so a holder whose
// lock was stolen after a >5s stall cannot delete the new
// holder's lock on its way out. Residual: a holder stalled
// (not just slow) for over 5s between heartbeats -- e.g. the
// whole process frozen by the installer -- can still be
// stolen from; the token check then at least keeps its
// unlock from compounding the damage, and writers re-check
// the generation guard inside the lock.

func lockStatusFile(dir string) (func(), error) {
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return nil, err
	}
	lockPath := filepath.Join(dir, "update-status.lock")
	var tokenBytes [8]byte
	_, _ = rand.Read(tokenBytes[:])
	token := fmt.Sprintf("%d-%x", os.Getpid(), tokenBytes)
	deadline := time.Now().Add(6 * time.Second)
	for {
		f, err := os.OpenFile(lockPath,
			os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0o644)
		if err == nil {
			_, _ = fmt.Fprintf(f, "%s\n", token)
			_ = f.Close()
			stop := make(chan struct{})
			go func() {
				ticker := time.NewTicker(time.Second)
				defer ticker.Stop()
				for {
					select {
					case <-stop:
						return
					case now := <-ticker.C:
						_ = os.Chtimes(lockPath, now, now)
					}
				}
			}()
			return func() {
				close(stop)
				if b, rerr := os.ReadFile(lockPath); rerr == nil &&
					strings.TrimSpace(string(b)) == token {
					_ = os.Remove(lockPath)
				}
			}, nil
		}
		if !os.IsExist(err) {
			return nil, err
		}
		if info, serr := os.Stat(lockPath); serr == nil &&
			time.Since(info.ModTime()) > 5*time.Second {
			_ = os.Remove(lockPath)
			continue
		}
		if time.Now().After(deadline) {
			return nil, fmt.Errorf("UPDATE_STATUS_LOCK_TIMEOUT")
		}
		time.Sleep(5 * time.Millisecond)
	}
}

func writeStatusLocked(dir string, st Status) error {
	b, err := json.Marshal(st)
	if err != nil {
		return err
	}
	tmp, err := os.CreateTemp(dir, "update-status-*.tmp")
	if err != nil {
		return err
	}
	tmpName := tmp.Name()
	defer os.Remove(tmpName)
	if _, err := tmp.Write(b); err != nil {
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
	return os.Rename(tmpName, filepath.Join(dir, "update-status.json"))
}

func readStatusFile(dir string) (Status, bool) {
	st, _, ok := ReadStatusFile(dir)
	return st, ok
}

// ReadStatusFile reads update-status.json from dir, returning
// the status and the file mtime (the fallback start time for
// legacy files without StartedAtMs, same as normalizeStatus).
// Exported for the MSI launch-gui gate: a silent install that
// is really the update watchdog's msiexec must relaunch the
// GUI even though UILevel=2 normally suppresses it.
func ReadStatusFile(dir string) (Status, time.Time, bool) {
	path := filepath.Join(dir, "update-status.json")
	b, err := os.ReadFile(path)
	if err != nil {
		return Status{}, time.Time{}, false
	}
	var st Status
	if json.Unmarshal(b, &st) != nil || st.State == "" {
		return Status{}, time.Time{}, false
	}
	var mtime time.Time
	if fi, err := os.Stat(path); err == nil {
		mtime = fi.ModTime()
	}
	return st, mtime, true
}

// WriteStatusFile atomically replaces the status file.
func WriteStatusFile(dir string, st Status) error {
	unlock, err := lockStatusFile(dir)
	if err != nil {
		return err
	}
	defer unlock()
	return writeStatusLocked(dir, st)
}

func isTerminalState(state string) bool {
	return state == "done" || state == "failed"
}

// MayWriteStatus is the generation+version guard for a
// writer belonging to cycle (myVersion, myGeneration)
// writing myState: a status from a newer generation is
// never overwritten, even for the same version; legacy
// unversioned writers (generation 0) never overwrite a
// generation-stamped cycle. Different-version active/done
// states keep the older version guard for legacy files.
// A terminal state (done/failed) of the writer's own cycle
// is sticky: the first terminal verdict wins, so a late
// same-generation "installing" (or the opposite terminal)
// cannot resurrect a finished cycle -- the service run
// goroutine and the detached watchdog both write for one
// cycle and either can finish last.
func MayWriteStatus(existing Status, myVersion string,
	myGeneration int64, myState string) bool {
	if existing.Generation > myGeneration {
		return false
	}
	if existing.Generation == myGeneration &&
		myVersion != "" && existing.Version == myVersion &&
		isTerminalState(existing.State) &&
		existing.State != myState {
		return false
	}
	if myVersion == "" || existing.Version == "" ||
		existing.Version == myVersion {
		return true
	}
	switch existing.State {
	case "downloading", "verifying", "installing", "done":
		return false
	}
	return true
}

// WriteStatusFileGuarded writes st only if MayWriteStatus
// allows it for the cycle st belongs to, atomically under
// the status lock. Returns whether the write happened.
func WriteStatusFileGuarded(dir string, st Status) (bool, error) {
	unlock, err := lockStatusFile(dir)
	if err != nil {
		return false, err
	}
	defer unlock()
	if existing, ok := readStatusFile(dir); ok &&
		!MayWriteStatus(existing, st.Version, st.Generation,
			st.State) {
		return false, nil
	}
	return true, writeStatusLocked(dir, st)
}

func (s *Service) writeStatusFile(st Status) error {
	return WriteStatusFile(s.deps.Dir, st)
}

func (s *Service) Status() Status {
	s.mu.Lock()
	defer s.mu.Unlock()
	now := time.Now()
	st := normalizeStatus(s.status, time.Time{}, now)
	if st.State != s.status.State ||
		st.StartedAtMs != s.status.StartedAtMs {
		// In-memory active state wedged past its timeout
		// (or a future start clamped): decay/clamp it so
		// Start can proceed, and persist so a restarted
		// service reads the same verdict. Decaying a
		// downloading/verifying run also cancels it and
		// invalidates its generation: the old goroutine
		// must not later write status/marker, stop the
		// tunnel, or truncate a newer cycle's MSI.
		if s.status.State == "downloading" ||
			s.status.State == "verifying" {
			if s.cancel != nil {
				s.cancel()
			}
			if s.gen <= st.Generation {
				s.gen = st.Generation + 1
			}
		}
		s.status = st
		_, _ = WriteStatusFileGuarded(s.deps.Dir, st)
	}
	// The watchdog writes its outcome to a file because the
	// service process is restarted by the MSI mid-install; a
	// fresh service reads done/failed from there.
	if st.State == "idle" || st.State == "installing" {
		if file, ok := readStatusFile(s.deps.Dir); ok {
			var mtime time.Time
			if info, err := os.Stat(s.statusFilePath()); err == nil {
				mtime = info.ModTime()
			}
			raw := file
			file = normalizeStatus(file, mtime, now)
			if (file.State == "downloading" ||
				file.State == "verifying") &&
				st.State == "idle" {
				// Downloading/verifying runs live in the
				// service process; a fresh process reading
				// one from disk means the previous process
				// died mid-run (restart/power). It will
				// never finish: fail it now instead of
				// blocking updates until the decay timeout.
				// Installing is different: the detached
				// watchdog survives the restart.
				file = Status{State: "failed",
					Version: file.Version, Percent: -1,
					Error:       "UPDATE_DOWNLOAD_INTERRUPTED",
					StartedAtMs: file.StartedAtMs,
					UpdatedAtMs: now.UnixMilli(),
					Generation:  file.Generation}
			}
			if file != raw {
				// Persist decay / clamp / interruption so
				// the stale file cannot resurrect on the
				// next read or restart. Guarded: a newer
				// cycle's status is never overwritten.
				if wrote, _ := WriteStatusFileGuarded(
					s.deps.Dir, file); wrote &&
					s.status.State == "installing" &&
					file.State == "failed" {
					s.status = file
				}
			}
			// A file state from an older generation than a
			// run this process already finished must not
			// resurrect over it.
			if st.State == "idle" ||
				file.Generation >= st.Generation {
				if s.status.State == "installing" &&
					file.Generation == s.status.Generation &&
					isTerminalState(file.State) {
					// Adopt the watchdog's terminal
					// verdict into memory too: leaving
					// memory at "installing" let a
					// later decay/claim path resurrect
					// installing over the finished
					// cycle.
					s.status = file
				}
				return file
			}
		}
	}
	if isTerminalState(st.State) {
		// The watchdog may have written the opposite
		// terminal verdict for this same cycle after this
		// process recorded its own (spawn reported failure
		// but the watchdog had in fact started). The file
		// is the cross-process record and its terminal
		// state is sticky (MayWriteStatus), so it wins
		// over the in-memory copy.
		if file, ok := readStatusFile(s.deps.Dir); ok &&
			file.Generation == st.Generation &&
			file.Version == st.Version &&
			isTerminalState(file.State) &&
			file.State != st.State {
			s.status = file
			return file
		}
	}
	return st
}

// isCurrent reports whether gen is still the live run and
// its context has not been cancelled by decay/supersede.
func (s *Service) isCurrent(ctx context.Context, gen int64) bool {
	if ctx.Err() != nil {
		return false
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.gen == gen
}

// setGen applies a status transition only for the current
// generation; a superseded run's transitions are dropped.
func (s *Service) setGen(gen int64, st Status) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.gen != gen {
		return false
	}
	if s.status.Generation == gen &&
		isTerminalState(s.status.State) &&
		s.status.State != st.State {
		// First terminal verdict of this cycle wins in
		// memory too (mirrors MayWriteStatus for the
		// file): a late installing/failed transition
		// must not resurrect or flip a finished cycle.
		return false
	}
	now := time.Now()
	if st.StartedAtMs <= 0 {
		if _, active := activeTimeout(st.State); active &&
			s.status.State == st.State &&
			s.status.Version == st.Version &&
			s.status.Generation == gen &&
			s.status.StartedAtMs > 0 {
			// Progress updates within one active state
			// keep the original start, or the timeout
			// would never fire.
			st.StartedAtMs = s.status.StartedAtMs
		} else if _, active := activeTimeout(st.State); active {
			st.StartedAtMs = now.UnixMilli()
		}
	}
	st.Generation = gen
	st.UpdatedAtMs = now.UnixMilli()
	s.status = st
	return true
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
		if s.cancel != nil {
			s.cancel()
		}
		s.status = st
	}
	// Claim the new cycle in the status file under its lock,
	// re-checking for a live watchdog install there: the
	// claim (downloading + new generation) is what makes a
	// late watchdog final-write from the previous cycle
	// generation-guarded off, even for the same version.
	unlock, err := lockStatusFile(s.deps.Dir)
	if err != nil {
		s.mu.Unlock()
		return Status{}, err
	}
	now := time.Now()
	gen := now.UnixMilli()
	if gen <= s.gen {
		gen = s.gen + 1
	}
	if file, ok := readStatusFile(s.deps.Dir); ok {
		var mtime time.Time
		if info, serr := os.Stat(s.statusFilePath()); serr == nil {
			mtime = info.ModTime()
		}
		file = normalizeStatus(file, mtime, now)
		if file.State == "installing" {
			// A watchdog install appeared between the
			// Status() check and the claim.
			unlock()
			s.mu.Unlock()
			return file, nil
		}
		if gen <= file.Generation {
			gen = file.Generation + 1
		}
	}
	st := Status{State: "downloading", Version: version,
		Percent: 0, StartedAtMs: now.UnixMilli(),
		UpdatedAtMs: now.UnixMilli(), Generation: gen}
	if err := writeStatusLocked(s.deps.Dir, st); err != nil {
		unlock()
		s.mu.Unlock()
		return Status{}, err
	}
	unlock()
	if s.cancel != nil {
		s.cancel()
	}
	ctx, cancel := context.WithCancel(context.Background())
	s.gen = gen
	s.cancel = cancel
	s.status = st
	s.mu.Unlock()
	go s.run(ctx, gen, version)
	return st, nil
}

func (s *Service) failGen(gen int64, version string, err error) {
	st := Status{State: "failed", Version: version, Percent: -1,
		Error: err.Error(), UpdatedAtMs: time.Now().UnixMilli(),
		Generation: gen}
	s.mu.Lock()
	if s.gen != gen {
		s.mu.Unlock()
		return // superseded run: no side effects at all
	}
	if s.status.Version == version &&
		s.status.Generation == gen {
		st.StartedAtMs = s.status.StartedAtMs
	}
	s.mu.Unlock()
	// Persist the outcome (generation-guarded) BEFORE the
	// in-memory transition, so a poll that observes
	// "failed" never races a status file that still says
	// "installing": after a service restart the file is
	// the only record, and a stale installing file
	// (spawn-watchdog failure) would otherwise read as an
	// install that never finishes.
	wrote, _ := WriteStatusFileGuarded(s.deps.Dir, st)
	if !wrote {
		// Refused: a newer cycle owns the file, or this
		// cycle already reached a terminal verdict there
		// (the watchdog finished first). Adopt that
		// verdict instead of flipping memory to failed
		// over a completed install, which sent the GUI
		// into a passive fallback racing nothing.
		if file, ok := readStatusFile(s.deps.Dir); ok &&
			file.Generation == gen &&
			file.Version == version &&
			isTerminalState(file.State) {
			s.mu.Lock()
			if s.gen == gen {
				s.status = file
			}
			s.mu.Unlock()
			return
		}
	}
	s.setGen(gen, st)
}

// ReconnectMarkerContent is the marker format the GUI parses:
// target version + unix-ms written (freshness window enforced
// GUI-side; an undated marker could misconnect weeks later).
func ReconnectMarkerContent(version string, now time.Time) string {
	return fmt.Sprintf("%s\n%d\n", version, now.UnixMilli())
}

func (s *Service) run(ctx context.Context, gen int64, version string) {
	msi, err := s.download(ctx, gen, version)
	if err != nil {
		if s.isCurrent(ctx, gen) {
			s.failGen(gen, version, err)
		}
		return
	}
	if !s.setGen(gen, Status{State: "verifying",
		Version: version, Percent: -1}) {
		_ = os.Remove(msi)
		return
	}
	if s.deps.VerifySignature != nil {
		if err := s.deps.VerifySignature(msi); err != nil {
			_ = os.Remove(msi)
			s.failGen(gen, version, err)
			return
		}
	}
	if !s.isCurrent(ctx, gen) {
		_ = os.Remove(msi)
		return
	}
	// Tunnel down before files move; marker first so the
	// relaunched GUI reconnects (also on install failure).
	// Not connected: clear any stale marker from an earlier
	// cycle so this update can never misconnect a user who
	// deliberately disconnected. Marker handling is
	// fail-closed and happens before the tunnel stops: if
	// the reconnect marker cannot be written we must not
	// drop a live tunnel with no restore record, and if a
	// stale marker cannot be cleared we must not install
	// over a user who deliberately disconnected and then
	// auto-connect them afterwards.
	if err := os.MkdirAll(s.deps.Dir, 0o755); err != nil {
		s.failGen(gen, version,
			fmt.Errorf("UPDATE_MARKER_WRITE_FAILED"))
		return
	}
	prepareMarker := func(wasConnected bool) error {
		if !s.isCurrent(ctx, gen) {
			return fmt.Errorf("UPDATE_SUPERSEDED")
		}
		if wasConnected {
			if err := s.writeReconnectMarker(version); err != nil {
				return fmt.Errorf(
					"UPDATE_MARKER_WRITE_FAILED")
			}
			return nil
		}
		return s.ClearReconnectMarker()
	}
	if s.deps.StopTunnelForUpdate != nil {
		// Atomic sample+marker+stop under the engine lock.
		if err := s.deps.StopTunnelForUpdate(
			prepareMarker); err != nil {
			if s.isCurrent(ctx, gen) {
				s.failGen(gen, version, err)
			}
			return
		}
	} else {
		// Fallback (tests / unwired): sample, marker, then
		// re-sample immediately before stopping so a tunnel
		// started/dropped in between is re-evaluated once;
		// the residual window is milliseconds.
		connected := s.deps.WasConnected != nil &&
			s.deps.WasConnected()
		if err := prepareMarker(connected); err != nil {
			s.failGen(gen, version, err)
			return
		}
		if nowConnected := s.deps.WasConnected != nil &&
			s.deps.WasConnected(); nowConnected != connected {
			connected = nowConnected
			if err := prepareMarker(connected); err != nil {
				s.failGen(gen, version, err)
				return
			}
		}
		if !s.isCurrent(ctx, gen) {
			return
		}
		if connected && s.deps.StopTunnel != nil {
			s.deps.StopTunnel()
		}
	}
	if !s.isCurrent(ctx, gen) {
		return
	}
	installing := Status{State: "installing", Version: version,
		Percent: -1, StartedAtMs: time.Now().UnixMilli(),
		UpdatedAtMs: time.Now().UnixMilli(), Generation: gen}
	// Written before spawning the watchdog, and the write
	// result is checked: the MSI restarts this service
	// mid-install, and the restarted process must read
	// "installing" (fresh, timestamped) rather than idle or
	// a stale downloading it would fail as interrupted, or
	// the GUI would fall back to a passive install racing
	// the running msiexec. The old unchecked write spawned
	// the watchdog even when the status never landed. A
	// spawn failure overwrites this with failed via
	// failGen(); a wedged install decays via
	// InstallingTimeout.
	wrote, werr := WriteStatusFileGuarded(s.deps.Dir, installing)
	if werr != nil {
		s.failGen(gen, version,
			fmt.Errorf("UPDATE_STATUS_WRITE_FAILED"))
		return
	}
	if !wrote {
		// A newer cycle, or this cycle's terminal verdict,
		// already owns the status file: this run must not
		// spawn an installer over it.
		return
	}
	if !s.setGen(gen, installing) {
		// Superseded between the file write and the memory
		// transition (decay bumped the generation; its
		// failed verdict is terminal-sticky in the file,
		// so the installing write above was either refused
		// or is superseded by the newer claim). Do not
		// spawn.
		return
	}
	if s.deps.SpawnWatchdog == nil {
		s.failGen(gen, version, fmt.Errorf("UPDATE_NOT_CONFIGURED"))
		return
	}
	if err := s.deps.SpawnWatchdog(msi, s.deps.GuiPath,
		s.deps.Dir); err != nil {
		s.failGen(gen, version, err)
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

func (s *Service) fetchJSON(parent context.Context, url string,
	out any) error {
	ctx, cancel := context.WithTimeout(parent, metadataTimeout)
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
func (s *Service) websiteAsset(ctx context.Context, version string) (assetInfo, error) {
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
	if err := s.fetchJSON(ctx, s.deps.WebsiteManifestURL, &man); err != nil {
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
func (s *Service) githubAsset(ctx context.Context, version string) (assetInfo, error) {
	var rel struct {
		TagName string `json:"tag_name"`
		Assets  []struct {
			Name   string `json:"name"`
			URL    string `json:"browser_download_url"`
			Digest string `json:"digest"`
			Size   int64  `json:"size"`
		} `json:"assets"`
	}
	if err := s.fetchJSON(ctx, s.deps.ReleaseAPIURL, &rel); err != nil {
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
// fallback never weakens the chain. The run context cancels
// both attempts when the run decays or is superseded.
func (s *Service) download(ctx context.Context, gen int64,
	version string) (string, error) {
	asset, webErr := s.websiteAsset(ctx, version)
	if webErr == nil {
		path, err := s.downloadAsset(ctx, gen, version, asset)
		if err == nil {
			return path, nil
		}
		webErr = err
	}
	if ctx.Err() != nil {
		return "", ctx.Err()
	}
	asset, ghErr := s.githubAsset(ctx, version)
	if ghErr == nil {
		path, err := s.downloadAsset(ctx, gen, version, asset)
		if err == nil {
			return path, nil
		}
		ghErr = err
	}
	return "", fmt.Errorf("UPDATE_FAILED website=%v github=%v",
		webErr, ghErr)
}

// MsiFileName is the per-generation installer name. Unique
// per cycle so a later download can never truncate the MSI
// a still-running (timed-out) msiexec is reading, and the
// watchdog can recover version+generation from the name.
func MsiFileName(version string, gen int64) string {
	return fmt.Sprintf("FlinkVPN-%s-g%d.msi", version, gen)
}

func (s *Service) downloadAsset(ctx context.Context, gen int64,
	version string, asset assetInfo) (string, error) {
	if err := os.MkdirAll(s.deps.Dir, 0o755); err != nil {
		return "", err
	}
	dlCtx, cancel := context.WithTimeout(ctx,
		PerSourceDownloadTimeout)
	defer cancel()
	req, err := http.NewRequestWithContext(dlCtx,
		http.MethodGet, asset.URL, nil)
	if err != nil {
		return "", err
	}
	dl, err := s.deps.HTTP.Do(req)
	if err != nil {
		return "", err
	}
	defer dl.Body.Close()
	if dl.StatusCode != 200 {
		return "", fmt.Errorf("UPDATE_DOWNLOAD_HTTP_%d", dl.StatusCode)
	}
	// Download into a unique temp file, renamed to the
	// per-generation MSI name only after the digest checks
	// out: a cancelled/superseded run leaves no partial MSI
	// behind and never truncates another cycle's file.
	f, err := os.CreateTemp(s.deps.Dir, "FlinkVPN-*.part")
	if err != nil {
		return "", err
	}
	tmpName := f.Name()
	defer os.Remove(tmpName)
	h := sha256.New()
	buf := make([]byte, 81920)
	var done int64
	for {
		if err := dlCtx.Err(); err != nil {
			f.Close()
			return "", err
		}
		n, rerr := dl.Body.Read(buf)
		if n > 0 {
			if _, werr := f.Write(buf[:n]); werr != nil {
				f.Close()
				return "", werr
			}
			h.Write(buf[:n])
			done += int64(n)
			if asset.Size > 0 {
				s.setGen(gen, Status{State: "downloading",
					Version: version,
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
		return "", fmt.Errorf("UPDATE_DIGEST_MISMATCH")
	}
	if !s.isCurrent(ctx, gen) {
		return "", fmt.Errorf("UPDATE_SUPERSEDED")
	}
	target := filepath.Join(s.deps.Dir, MsiFileName(version, gen))
	if err := os.Rename(tmpName, target); err != nil {
		return "", err
	}
	return target, nil
}
