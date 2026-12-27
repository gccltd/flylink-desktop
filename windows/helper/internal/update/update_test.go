package update

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestVersion(t *testing.T) {
	if !ValidVersion("0.2.1") || ValidVersion("v0.2.1") || ValidVersion("../x") {
		t.Fatal("version validation")
	}
	if !Newer("0.2.1", "0.2.0") || Newer("0.2.0", "0.2.0") || Newer("0.1.9", "0.2.0") {
		t.Fatal("newer compare")
	}
	s := New(Deps{CurrentVersion: "0.2.0", Dir: t.TempDir()})
	if _, err := s.Start("0.2.0"); err == nil {
		t.Fatal("same version must refuse")
	}
	if _, err := s.Start("bad"); err == nil {
		t.Fatal("bad version must refuse")
	}
}

// Website-first resolution with GitHub fallback (v0.2.7): the
// manifest sha256 feeds the same digest check as the GitHub
// digest; a bad/unreachable manifest falls back, never installs
// unverified.
func TestDownloadWebsiteFirstGitHubFallback(t *testing.T) {
	msi := []byte("fake-msi-bytes")
	sum := sha256.Sum256(msi)
	digest := hex.EncodeToString(sum[:])

	assetSrv := httptest.NewServer(http.HandlerFunc(
		func(w http.ResponseWriter, r *http.Request) {
			_, _ = w.Write(msi)
		}))
	defer assetSrv.Close()

	manifest := func(version, sha string) *httptest.Server {
		return httptest.NewServer(http.HandlerFunc(
			func(w http.ResponseWriter, r *http.Request) {
				fmt.Fprintf(w, `{"schemaVersion":1,`+
					`"product":"flinkvpn-desktop","version":%q,`+
					`"tag":"v%s","assets":{"windows":{`+
					`"name":"FlinkVPN-%s.msi","url":%q,`+
					`"sha256":%q,"size":%d}}}`,
					version, version, version,
					assetSrv.URL+"/FlinkVPN-"+version+".msi",
					sha, len(msi))
			}))
	}
	github := func(version string) *httptest.Server {
		return httptest.NewServer(http.HandlerFunc(
			func(w http.ResponseWriter, r *http.Request) {
				fmt.Fprintf(w, `{"tag_name":"v%s","assets":[{`+
					`"name":"FlinkVPN-%s.msi",`+
					`"browser_download_url":%q,`+
					`"digest":"sha256:%s","size":%d}]}`,
					version, version,
					assetSrv.URL+"/FlinkVPN-"+version+".msi",
					digest, len(msi))
			}))
	}
	down := httptest.NewServer(http.HandlerFunc(
		func(w http.ResponseWriter, r *http.Request) {
			http.Error(w, "nope", http.StatusServiceUnavailable)
		}))
	defer down.Close()

	newSvc := func(web, gh string) *Service {
		svc := New(Deps{CurrentVersion: "0.2.6", Dir: t.TempDir(),
			WebsiteManifestURL: web, ReleaseAPIURL: gh})
		svc.gen = 7 // as Start would claim
		return svc
	}

	// Website manifest alone resolves and verifies.
	web := manifest("0.2.7", digest)
	defer web.Close()
	path, err := newSvc(web.URL, down.URL).download(context.Background(), 7, "0.2.7")
	if err != nil || !strings.HasSuffix(path, "FlinkVPN-0.2.7-g7.msi") {
		t.Fatalf("website path: %v %q", err, path)
	}

	// Website down -> GitHub fallback resolves and verifies.
	gh := github("0.2.7")
	defer gh.Close()
	if _, err := newSvc(down.URL, gh.URL).download(context.Background(), 7, "0.2.7"); err != nil {
		t.Fatalf("github fallback: %v", err)
	}

	// Website manifest for another version -> GitHub fallback,
	// never the mismatched manifest asset.
	stale := manifest("0.2.6", digest)
	defer stale.Close()
	if _, err := newSvc(stale.URL, gh.URL).download(context.Background(), 7, "0.2.7"); err != nil {
		t.Fatalf("stale manifest fallback: %v", err)
	}

	// Both sources down -> error, nothing downloaded.
	if _, err := newSvc(down.URL, down.URL).download(context.Background(), 7, "0.2.7"); err == nil {
		t.Fatal("both down must fail")
	}

	// Manifest digest mismatch -> GitHub fallback still carries
	// the update (both sources pass the same digest check).
	bad := manifest("0.2.7", strings.Repeat("0", 64))
	defer bad.Close()
	if _, err := newSvc(bad.URL, gh.URL).download(context.Background(), 7, "0.2.7"); err != nil {
		t.Fatalf("digest mismatch fallback: %v", err)
	}

	// Digest mismatch with GitHub down -> rejected and removed.
	svc := newSvc(bad.URL, down.URL)
	if _, err := svc.download(context.Background(), 7, "0.2.7"); err == nil ||
		!strings.Contains(err.Error(), "DIGEST_MISMATCH") {
		t.Fatalf("digest mismatch: %v", err)
	}
	if matches, _ := filepath.Glob(filepath.Join(svc.deps.Dir,
		"FlinkVPN-*.msi")); len(matches) != 0 {
		t.Fatalf("mismatched download must be removed: %v", matches)
	}
	if matches, _ := filepath.Glob(filepath.Join(svc.deps.Dir,
		"*.part")); len(matches) != 0 {
		t.Fatalf("partial download left behind: %v", matches)
	}
}

// Reconnect-marker + watchdog-failure contract: marker is
// timestamped, written only when a tunnel was live, stale
// markers are cleared for a disconnected update, a watchdog
// spawn failure persists "failed" (not a forever-installing
// status file), and Start is idempotent across the service
// restart an installing watchdog causes.
func TestReconnectMarkerAndWatchdogFailure(t *testing.T) {
	if got := ReconnectMarkerContent("0.2.10",
		time.UnixMilli(1800000000000)); got != "0.2.10\n1800000000000\n" {
		t.Fatalf("marker content %q", got)
	}

	msi := []byte("fake-msi-bytes")
	sum := sha256.Sum256(msi)
	digest := hex.EncodeToString(sum[:])
	srv := httptest.NewServer(http.HandlerFunc(
		func(w http.ResponseWriter, r *http.Request) {
			if strings.HasSuffix(r.URL.Path, ".msi") {
				_, _ = w.Write(msi)
				return
			}
			fmt.Fprintf(w, `{"schemaVersion":1,`+
				`"product":"flinkvpn-desktop","version":"0.2.7",`+
				`"assets":{"windows":{"name":"FlinkVPN-0.2.7.msi",`+
				`"url":%q,"sha256":%q,"size":%d}}}`,
				"http://"+r.Host+"/FlinkVPN-0.2.7.msi",
				digest, len(msi))
		}))
	defer srv.Close()

	run := func(connected bool, spawnErr error) (string, Status) {
		dir := t.TempDir()
		// Stale marker from an earlier cycle.
		_ = os.WriteFile(filepath.Join(dir, "update-reconnect"),
			[]byte("0.2.6\n1\n"), 0o644)
		svc := New(Deps{
			CurrentVersion: "0.2.6", Dir: dir,
			WebsiteManifestURL: srv.URL,
			ReleaseAPIURL:      srv.URL,
			WasConnected:       func() bool { return connected },
			StopTunnel:         func() {},
			SpawnWatchdog: func(string, string, string) error {
				return spawnErr
			},
		})
		if _, err := svc.Start("0.2.7"); err != nil {
			t.Fatalf("start: %v", err)
		}
		deadline := time.Now().Add(10 * time.Second)
		for time.Now().Before(deadline) {
			st := svc.Status()
			if st.State == "failed" || st.State == "installing" {
				// installing with a nil spawn error is the
				// terminal state of run() in this test.
				if st.State == "failed" || spawnErr == nil {
					return dir, st
				}
			}
			time.Sleep(10 * time.Millisecond)
		}
		t.Fatalf("update never settled: %+v", svc.Status())
		return dir, Status{}
	}

	// Connected + watchdog spawns: fresh timestamped marker.
	dir, st := run(true, nil)
	if st.State != "installing" {
		t.Fatalf("state %q", st.State)
	}
	b, err := os.ReadFile(filepath.Join(dir, "update-reconnect"))
	if err != nil || !strings.HasPrefix(string(b), "0.2.7\n") ||
		len(strings.Split(strings.TrimSpace(string(b)), "\n")) != 2 {
		t.Fatalf("marker %q err %v", b, err)
	}

	// Disconnected: stale marker cleared, never misconnect.
	dir, _ = run(false, nil)
	if _, err := os.Stat(filepath.Join(dir,
		"update-reconnect")); !os.IsNotExist(err) {
		t.Fatal("stale marker must be cleared when disconnected")
	}

	// Watchdog spawn failure: marker kept for next launch,
	// status file says failed (not forever installing).
	dir, st = run(true, fmt.Errorf("spawn boom"))
	if st.State != "failed" {
		t.Fatalf("state %q", st.State)
	}
	b, _ = os.ReadFile(filepath.Join(dir, "update-status.json"))
	if !strings.Contains(string(b), `"state":"failed"`) {
		t.Fatalf("status file %q", b)
	}
	if _, err := os.Stat(filepath.Join(dir,
		"update-reconnect")); err != nil {
		t.Fatal("marker must survive watchdog failure")
	}

	// Fresh service (post-MSI restart) with an installing
	// status file: Start returns it, never double-installs.
	dir = t.TempDir()
	_ = os.WriteFile(filepath.Join(dir, "update-status.json"),
		[]byte(`{"state":"installing","version":"0.2.7","percent":-1}`),
		0o644)
	svc := New(Deps{CurrentVersion: "0.2.6", Dir: dir})
	st, err = svc.Start("0.2.7")
	if err != nil || st.State != "installing" {
		t.Fatalf("installing idempotent: %+v %v", st, err)
	}
}

// P1 regression: a wedged "installing" status (watchdog
// killed / power cut / hung msiexec) must decay to failed
// after InstallingTimeout instead of blocking every future
// silent update forever. Legacy status files without a
// timestamp are judged by file mtime.
func TestStaleInstallingDecaysToFailed(t *testing.T) {
	now := time.Now()
	// normalizeStatus table (pure).
	fresh := Status{State: "installing", Version: "0.2.7",
		StartedAtMs: now.Add(-time.Minute).UnixMilli()}
	if got := normalizeStatus(fresh, time.Time{}, now); got.State != "installing" {
		t.Fatalf("fresh installing decayed: %+v", got)
	}
	stale := Status{State: "installing", Version: "0.2.7",
		StartedAtMs: now.Add(-InstallingTimeout - time.Minute).UnixMilli()}
	got := normalizeStatus(stale, time.Time{}, now)
	if got.State != "failed" || got.Error != "UPDATE_INSTALL_TIMEOUT" {
		t.Fatalf("stale installing not decayed: %+v", got)
	}
	// Future start (clock moved back) is clamped, not stale.
	future := Status{State: "installing", Version: "0.2.7",
		StartedAtMs: now.Add(2 * time.Hour).UnixMilli()}
	if got := normalizeStatus(future, time.Time{}, now); got.State != "installing" ||
		got.StartedAtMs != now.UnixMilli() {
		t.Fatalf("future installing not clamped to now: %+v", got)
	}
	// Legacy: no timestamp, mtime is the clock.
	legacy := Status{State: "installing", Version: "0.2.7"}
	if got := normalizeStatus(legacy,
		now.Add(-InstallingTimeout-time.Minute), now); got.State != "failed" {
		t.Fatalf("legacy stale installing not decayed: %+v", got)
	}
	if got := normalizeStatus(legacy, now, now); got.State != "installing" ||
		got.StartedAtMs == 0 {
		t.Fatalf("legacy fresh installing: %+v", got)
	}

	down := httptest.NewServer(http.HandlerFunc(
		func(w http.ResponseWriter, r *http.Request) {
			http.Error(w, "nope", http.StatusServiceUnavailable)
		}))
	defer down.Close()

	// Stale installing file: Status reports failed, the decay
	// is persisted, and Start proceeds with a new attempt
	// (which then fails on download against the down server)
	// instead of idempotently returning installing forever.
	dir := t.TempDir()
	staleJSON := fmt.Sprintf(
		`{"state":"installing","version":"0.2.7","percent":-1,"startedAtMs":%d}`,
		now.Add(-InstallingTimeout-time.Hour).UnixMilli())
	_ = os.WriteFile(filepath.Join(dir, "update-status.json"),
		[]byte(staleJSON), 0o644)
	svc := New(Deps{CurrentVersion: "0.2.6", Dir: dir,
		WebsiteManifestURL: down.URL, ReleaseAPIURL: down.URL})
	if st := svc.Status(); st.State != "failed" ||
		st.Error != "UPDATE_INSTALL_TIMEOUT" {
		t.Fatalf("stale file status: %+v", st)
	}
	b, _ := os.ReadFile(filepath.Join(dir, "update-status.json"))
	if !strings.Contains(string(b), `"state":"failed"`) {
		t.Fatalf("decay not persisted: %s", b)
	}
	if _, err := svc.Start("0.2.7"); err != nil {
		t.Fatalf("start after stale installing: %v", err)
	}
	deadline := time.Now().Add(10 * time.Second)
	for svc.Status().State != "failed" && time.Now().Before(deadline) {
		time.Sleep(10 * time.Millisecond)
	}
	if st := svc.Status(); st.State != "failed" ||
		!strings.Contains(st.Error, "UPDATE_FAILED") {
		t.Fatalf("new attempt after stale installing: %+v", st)
	}

	// Legacy installing file with an old mtime decays too.
	dir = t.TempDir()
	path := filepath.Join(dir, "update-status.json")
	_ = os.WriteFile(path,
		[]byte(`{"state":"installing","version":"0.2.7","percent":-1}`),
		0o644)
	old := now.Add(-InstallingTimeout - time.Hour)
	_ = os.Chtimes(path, old, old)
	svc = New(Deps{CurrentVersion: "0.2.6", Dir: dir})
	if st := svc.Status(); st.State != "failed" {
		t.Fatalf("legacy stale file status: %+v", st)
	}

	// Fresh installing still blocks a second update.
	dir = t.TempDir()
	freshJSON := fmt.Sprintf(
		`{"state":"installing","version":"0.2.7","percent":-1,"startedAtMs":%d}`,
		now.UnixMilli())
	_ = os.WriteFile(filepath.Join(dir, "update-status.json"),
		[]byte(freshJSON), 0o644)
	svc = New(Deps{CurrentVersion: "0.2.6", Dir: dir,
		WebsiteManifestURL: down.URL, ReleaseAPIURL: down.URL})
	st, err := svc.Start("0.2.7")
	if err != nil || st.State != "installing" {
		t.Fatalf("fresh installing must stay idempotent: %+v %v", st, err)
	}
}

// P1 regression: the service marker clear (IPC path) removes
// the marker and is idempotent; a marker that cannot be
// written fails the update before the tunnel is stopped.
func TestClearReconnectMarkerAndMarkerFailClosed(t *testing.T) {
	dir := t.TempDir()
	svc := New(Deps{CurrentVersion: "0.2.6", Dir: dir})
	if err := svc.ClearReconnectMarker(); err != nil {
		t.Fatalf("clear missing marker: %v", err)
	}
	_ = os.WriteFile(svc.MarkerPath(),
		[]byte(ReconnectMarkerContent("0.2.7", time.Now())), 0o644)
	if err := svc.ClearReconnectMarker(); err != nil {
		t.Fatalf("clear marker: %v", err)
	}
	if _, err := os.Stat(svc.MarkerPath()); !os.IsNotExist(err) {
		t.Fatal("marker still present after clear")
	}

	// Marker path occupied by a directory: write fails, the
	// update must fail closed with the tunnel untouched.
	msi := []byte("fake-msi-bytes")
	sum := sha256.Sum256(msi)
	digest := hex.EncodeToString(sum[:])
	srv := httptest.NewServer(http.HandlerFunc(
		func(w http.ResponseWriter, r *http.Request) {
			if strings.HasSuffix(r.URL.Path, ".msi") {
				_, _ = w.Write(msi)
				return
			}
			fmt.Fprintf(w, `{"schemaVersion":1,`+
				`"product":"flinkvpn-desktop","version":"0.2.7",`+
				`"assets":{"windows":{"name":"FlinkVPN-0.2.7.msi",`+
				`"url":%q,"sha256":%q,"size":%d}}}`,
				"http://"+r.Host+"/FlinkVPN-0.2.7.msi",
				digest, len(msi))
		}))
	defer srv.Close()
	dir = t.TempDir()
	_ = os.MkdirAll(filepath.Join(dir, "update-reconnect"), 0o755)
	stopped := false
	svc = New(Deps{
		CurrentVersion: "0.2.6", Dir: dir,
		WebsiteManifestURL: srv.URL, ReleaseAPIURL: srv.URL,
		WasConnected:  func() bool { return true },
		StopTunnel:    func() { stopped = true },
		SpawnWatchdog: func(string, string, string) error { return nil },
	})
	if _, err := svc.Start("0.2.7"); err != nil {
		t.Fatalf("start: %v", err)
	}
	deadline := time.Now().Add(10 * time.Second)
	for svc.Status().State != "failed" && time.Now().Before(deadline) {
		time.Sleep(10 * time.Millisecond)
	}
	st := svc.Status()
	if st.State != "failed" || st.Error != "UPDATE_MARKER_WRITE_FAILED" {
		t.Fatalf("marker write failure status: %+v", st)
	}
	if stopped {
		t.Fatal("tunnel stopped despite marker write failure")
	}
}

// P1 regression (round 2): the downloading decay must exceed
// the worst legitimate dual-source download, and decaying a
// run must cancel it and generation-guard every side effect
// (status/marker/tunnel/MSI) so the old goroutine cannot
// install over a passive fallback or a newer cycle.
func TestDownloadTimeoutAlignmentAndGenerationCancel(t *testing.T) {
	if DownloadingTimeout <= 2*(PerSourceDownloadTimeout+metadataTimeout) {
		t.Fatalf("downloading decay %v does not exceed dual-source worst %v",
			DownloadingTimeout,
			2*(PerSourceDownloadTimeout+metadataTimeout))
	}

	// Blocking asset server: download hangs until cancelled.
	msi := []byte("fake-msi-bytes")
	sum := sha256.Sum256(msi)
	digest := hex.EncodeToString(sum[:])
	release := make(chan struct{})
	srv := httptest.NewServer(http.HandlerFunc(
		func(w http.ResponseWriter, r *http.Request) {
			if strings.HasSuffix(r.URL.Path, ".msi") {
				<-release
				_, _ = w.Write(msi)
				return
			}
			fmt.Fprintf(w, `{"schemaVersion":1,`+
				`"product":"flinkvpn-desktop","version":"0.2.7",`+
				`"assets":{"windows":{"name":"FlinkVPN-0.2.7.msi",`+
				`"url":%q,"sha256":%q,"size":%d}}}`,
				"http://"+r.Host+"/FlinkVPN-0.2.7.msi",
				digest, len(msi))
		}))
	defer srv.Close()
	defer close(release)

	dir := t.TempDir()
	stopped, spawned := false, false
	svc := New(Deps{
		CurrentVersion: "0.2.6", Dir: dir,
		WebsiteManifestURL: srv.URL, ReleaseAPIURL: srv.URL,
		WasConnected: func() bool { return true },
		StopTunnel:   func() { stopped = true },
		SpawnWatchdog: func(string, string, string) error {
			spawned = true
			return nil
		},
	})
	st, err := svc.Start("0.2.7")
	if err != nil || st.Generation == 0 {
		t.Fatalf("start: %+v %v", st, err)
	}
	oldGen := st.Generation
	// Backdate past the decay timeout; the GUI poll (Status)
	// must decay + cancel the run.
	svc.mu.Lock()
	svc.status.StartedAtMs = time.Now().
		Add(-DownloadingTimeout - time.Minute).UnixMilli()
	svc.mu.Unlock()
	if st := svc.Status(); st.State != "failed" ||
		st.Error != "UPDATE_DOWNLOAD_TIMEOUT" {
		t.Fatalf("decayed status: %+v", st)
	}
	// The superseded run can no longer move status.
	if svc.setGen(oldGen, Status{State: "installing",
		Version: "0.2.7"}) {
		t.Fatal("superseded generation set status")
	}
	svc.failGen(oldGen, "0.2.7", fmt.Errorf("late failure"))
	if st := svc.Status(); st.Error != "UPDATE_DOWNLOAD_TIMEOUT" {
		t.Fatalf("superseded generation overwrote status: %+v", st)
	}
	time.Sleep(300 * time.Millisecond)
	if stopped || spawned {
		t.Fatal("cancelled run stopped tunnel or spawned watchdog")
	}
	if _, err := os.Stat(filepath.Join(dir,
		"update-reconnect")); !os.IsNotExist(err) {
		t.Fatal("cancelled run wrote reconnect marker")
	}
	if matches, _ := filepath.Glob(filepath.Join(dir,
		"FlinkVPN-*.msi")); len(matches) != 0 {
		t.Fatalf("cancelled run left MSI: %v", matches)
	}
	if matches, _ := filepath.Glob(filepath.Join(dir,
		"*.part")); len(matches) != 0 {
		t.Fatalf("cancelled run left partial: %v", matches)
	}
}

// P2 regression: identity-checked marker clear never deletes
// a newer cycle's marker; generation-guarded status writes
// never clobber a newer same-version cycle; a downloading
// status file from a dead service process fails fast; a
// future installing timestamp is clamped on disk.
func TestMarkerIdentityGuardedWriteAndRestartStates(t *testing.T) {
	dir := t.TempDir()
	svc := New(Deps{CurrentVersion: "0.2.6", Dir: dir})
	now := time.Now()
	_ = os.WriteFile(svc.MarkerPath(),
		[]byte(ReconnectMarkerContent("0.2.7", now)), 0o644)
	cleared, err := svc.ClearReconnectMarkerIf("0.2.7",
		now.Add(-time.Hour).UnixMilli())
	if err != nil || cleared {
		t.Fatalf("mismatched clear: %v %v", cleared, err)
	}
	if _, err := os.Stat(svc.MarkerPath()); err != nil {
		t.Fatal("newer marker deleted by stale pending clear")
	}
	cleared, err = svc.ClearReconnectMarkerIf("0.2.7",
		now.UnixMilli())
	if err != nil || !cleared {
		t.Fatalf("matching clear: %v %v", cleared, err)
	}

	// Same version, newer generation in file: old writer loses.
	_ = WriteStatusFile(dir, Status{State: "downloading",
		Version: "0.2.7", Generation: 10})
	wrote, err := WriteStatusFileGuarded(dir, Status{
		State: "failed", Version: "0.2.7", Generation: 9,
		Error: "UPDATE_INSTALL_FAILED"})
	if err != nil || wrote {
		t.Fatalf("stale watchdog write: %v %v", wrote, err)
	}
	if file, _ := readStatusFile(dir); file.State != "downloading" ||
		file.Generation != 10 {
		t.Fatalf("newer cycle clobbered: %+v", file)
	}
	wrote, _ = WriteStatusFileGuarded(dir, Status{
		State: "done", Version: "0.2.7", Generation: 10})
	if !wrote {
		t.Fatal("own-generation write refused")
	}

	// Fresh downloading file + fresh process = interrupted.
	dir = t.TempDir()
	_ = WriteStatusFile(dir, Status{State: "downloading",
		Version: "0.2.7", Generation: 5,
		StartedAtMs: now.UnixMilli()})
	svc = New(Deps{CurrentVersion: "0.2.6", Dir: dir})
	if st := svc.Status(); st.State != "failed" ||
		st.Error != "UPDATE_DOWNLOAD_INTERRUPTED" {
		t.Fatalf("interrupted download status: %+v", st)
	}

	// Future installing start: clamped and persisted.
	dir = t.TempDir()
	_ = WriteStatusFile(dir, Status{State: "installing",
		Version: "0.2.7", Generation: 5,
		StartedAtMs: now.Add(2 * time.Hour).UnixMilli()})
	svc = New(Deps{CurrentVersion: "0.2.6", Dir: dir})
	if st := svc.Status(); st.State != "installing" ||
		st.StartedAtMs > time.Now().UnixMilli() {
		t.Fatalf("future installing status: %+v", st)
	}
	file, _ := readStatusFile(dir)
	if file.StartedAtMs > time.Now().UnixMilli() ||
		file.StartedAtMs < now.Add(-time.Minute).UnixMilli() {
		t.Fatalf("future clamp not persisted: %+v", file)
	}
}

// P1/P2 regression (round 3): the service marker write is
// atomic (temp + rename, no torn read, no temp residue) and
// identity clear is mutually exclusive with writes, so a
// stale pending clear can never delete a newer cycle's
// marker; same-generation terminal status is sticky in file
// and memory.
func TestMarkerAtomicWriteIdentityClearAndTerminalSticky(t *testing.T) {
	dir := t.TempDir()
	svc := New(Deps{CurrentVersion: "0.2.6", Dir: dir})

	if err := svc.writeReconnectMarker("0.2.7"); err != nil {
		t.Fatalf("write marker: %v", err)
	}
	b, err := os.ReadFile(svc.MarkerPath())
	if err != nil {
		t.Fatalf("read marker: %v", err)
	}
	lines := strings.Split(strings.TrimSpace(string(b)), "\n")
	if len(lines) != 2 || lines[0] != "0.2.7" {
		t.Fatalf("marker content = %q", b)
	}
	firstMs := lines[1]
	if temps, _ := filepath.Glob(filepath.Join(dir,
		"update-reconnect-*.tmp")); len(temps) != 0 {
		t.Fatalf("marker temp residue: %v", temps)
	}

	// A newer cycle rewrites the marker; the stale identity
	// clear for the first instance must not delete it.
	time.Sleep(2 * time.Millisecond)
	if err := svc.writeReconnectMarker("0.2.8"); err != nil {
		t.Fatalf("rewrite marker: %v", err)
	}
	b, _ = os.ReadFile(svc.MarkerPath())
	lines = strings.Split(strings.TrimSpace(string(b)), "\n")
	if len(lines) != 2 || lines[0] != "0.2.8" || lines[1] == firstMs {
		t.Fatalf("rewritten marker = %q", b)
	}
	var firstMsInt int64
	if _, err := fmt.Sscan(firstMs, &firstMsInt); err != nil {
		t.Fatal(err)
	}
	cleared, err := svc.ClearReconnectMarkerIf("0.2.7", firstMsInt)
	if err != nil || cleared {
		t.Fatalf("stale identity clear: cleared=%v err=%v", cleared, err)
	}
	if _, err := os.Stat(svc.MarkerPath()); err != nil {
		t.Fatal("newer marker deleted by stale identity clear")
	}

	// Concurrent writers + identity clears: the marker on
	// disk is always a complete two-line record (never a
	// torn half-write), whatever the interleaving.
	done := make(chan struct{})
	go func() {
		defer close(done)
		for i := 0; i < 50; i++ {
			_ = svc.writeReconnectMarker("0.2.9")
			_, _ = svc.ClearReconnectMarkerIf("0.2.7", firstMsInt)
		}
	}()
	for i := 0; i < 50; i++ {
		if b, err := os.ReadFile(svc.MarkerPath()); err == nil {
			ls := strings.Split(strings.TrimSpace(string(b)), "\n")
			if len(ls) != 2 || ls[0] == "" || ls[1] == "" {
				t.Fatalf("torn marker read: %q", b)
			}
		}
	}
	<-done

	// Same-generation terminal sticky in the file: a late
	// installing or opposite terminal cannot flip done.
	dir = t.TempDir()
	_ = WriteStatusFile(dir, Status{State: "done",
		Version: "0.2.7", Generation: 10})
	for _, st := range []Status{
		{State: "installing", Version: "0.2.7", Generation: 10},
		{State: "failed", Version: "0.2.7", Generation: 10,
			Error: "late"},
	} {
		wrote, err := WriteStatusFileGuarded(dir, st)
		if err != nil || wrote {
			t.Fatalf("terminal flip %s: wrote=%v err=%v",
				st.State, wrote, err)
		}
	}
	if file, _ := readStatusFile(dir); file.State != "done" {
		t.Fatalf("terminal status flipped: %+v", file)
	}
	// A newer generation may still claim (Start's claim
	// write itself bypasses the guard under the lock; the
	// guard must at least not block a newer cycle).
	wrote, err := WriteStatusFileGuarded(dir, Status{
		State: "downloading", Version: "0.2.7", Generation: 11})
	if err != nil || !wrote {
		t.Fatalf("newer generation claim: wrote=%v err=%v", wrote, err)
	}

	// Memory: setGen cannot resurrect installing over a
	// terminal verdict, and failGen adopts the file's done
	// instead of flipping memory to failed.
	dir = t.TempDir()
	svc = New(Deps{CurrentVersion: "0.2.6", Dir: dir})
	svc.gen = 10
	svc.status = Status{State: "installing", Version: "0.2.7",
		Generation: 10}
	_ = WriteStatusFile(dir, Status{State: "done",
		Version: "0.2.7", Generation: 10})
	svc.failGen(10, "0.2.7", fmt.Errorf("spawn boom"))
	if st := svc.Status(); st.State != "done" {
		t.Fatalf("failGen flipped done cycle: %+v", st)
	}
	if svc.setGen(10, Status{State: "installing",
		Version: "0.2.7"}) {
		t.Fatal("setGen resurrected installing over done")
	}
	if st := svc.Status(); st.State != "done" {
		t.Fatalf("status after resurrection attempt: %+v", st)
	}
}
