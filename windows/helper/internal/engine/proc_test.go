package engine

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

// TestHelperProcess is the fake Mihomo: reads config from stdin,
// serves /version on the controller address from the environment with
// the per-session secret, and echoes the config hash as the version so
// the test can prove stdin delivery. It also prints a secret-shaped
// log line to prove redaction.
func TestHelperProcess(t *testing.T) {
	if os.Getenv("FLYLINK_FAKE_MIHOMO") != "1" {
		return
	}
	config, _ := io.ReadAll(os.Stdin)
	sum := sha256.Sum256(config)
	fmt.Printf("fake mihomo up password: should-not-leak config-bytes=%d\n", len(config))
	ctrl := os.Getenv("CLASH_OVERRIDE_EXTERNAL_CONTROLLER")
	secret := os.Getenv("CLASH_OVERRIDE_SECRET")
	mux := http.NewServeMux()
	mux.HandleFunc("/version", func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer "+secret {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		fmt.Fprintf(w, `{"version":"fake-%s"}`, hex.EncodeToString(sum[:])[:12])
	})
	_ = http.ListenAndServe(ctrl, mux)
	os.Exit(0)
}

type logSink struct {
	mu    sync.Mutex
	lines []string
}

func (l *logSink) add(s string) {
	l.mu.Lock()
	l.lines = append(l.lines, s)
	l.mu.Unlock()
}
func (l *logSink) joined() string {
	l.mu.Lock()
	defer l.mu.Unlock()
	return strings.Join(l.lines, "\n")
}

func fakeMihomo(t *testing.T, stateDir string, logs *logSink) *MihomoProcess {
	t.Helper()
	data, err := os.ReadFile(os.Args[0])
	if err != nil {
		t.Fatalf("read fake engine binary: %v", err)
	}
	sum := sha256.Sum256(data)
	return &MihomoProcess{
		Path:         os.Args[0],
		PinnedSHA256: hex.EncodeToString(sum[:]),
		Args:         []string{"-test.run=TestHelperProcess", "--"},
		ExtraEnv:     []string{"FLYLINK_FAKE_MIHOMO=1"},
		StateDir:     stateDir,
		Log:          logs.add,
	}
}

func TestMihomoProcessLifecycleStdinAndRedaction(t *testing.T) {
	stateDir := t.TempDir()
	logs := &logSink{}
	p := fakeMihomo(t, stateDir, logs)
	config := []byte("tun:\n  device: FlyLinkTun\npassword: config-secret\n")
	if err := p.Start(context.Background(), config); err != nil {
		t.Fatalf("start: %v", err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	if err := p.Healthy(ctx); err != nil {
		t.Fatalf("healthy: %v logs=%s", err, logs.joined())
	}
	sum := sha256.Sum256(config)
	wantVer := "fake-" + hex.EncodeToString(sum[:])[:12]
	if p.Version() != wantVer {
		t.Fatalf("version = %q, want %q (stdin config not delivered intact)", p.Version(), wantVer)
	}
	if p.PID() <= 0 {
		t.Fatal("no pid")
	}
	if err := p.Stop(context.Background()); err != nil {
		t.Fatalf("stop: %v", err)
	}
	// Session dir removed, no residue.
	entries, _ := os.ReadDir(stateDir)
	if len(entries) != 0 {
		t.Fatalf("residue in state dir: %v", entries)
	}
	joined := logs.joined()
	if strings.Contains(joined, "should-not-leak") || strings.Contains(joined, "config-secret") {
		t.Fatalf("secret leaked into logs: %s", joined)
	}
}

func TestMihomoBinaryMissingAndHashPin(t *testing.T) {
	p := &MihomoProcess{Path: filepath.Join(t.TempDir(), "nope.exe")}
	if err := p.Start(context.Background(), []byte("x")); CategoryOf(err) != CatBinaryMissing {
		t.Fatalf("missing binary category = %v", err)
	}
	p2 := &MihomoProcess{Path: os.Args[0], PinnedSHA256: strings.Repeat("0", 64)}
	if err := p2.VerifyBinary(); CategoryOf(err) != CatBinaryHash {
		t.Fatalf("hash pin category = %v", err)
	}
	data, err := os.ReadFile(os.Args[0])
	if err != nil {
		t.Skip("cannot read test binary")
	}
	sum := sha256.Sum256(data)
	p3 := &MihomoProcess{Path: os.Args[0], PinnedSHA256: hex.EncodeToString(sum[:])}
	if err := p3.VerifyBinary(); err != nil {
		t.Fatalf("correct pin rejected: %v", err)
	}
	p4 := &MihomoProcess{Path: os.Args[0]}
	if err := p4.VerifyBinary(); CategoryOf(err) != CatBinaryHash {
		t.Fatalf("empty pin must refuse fail-closed, category = %v", err)
	}
}

func TestCleanCrashResidue(t *testing.T) {
	dir := t.TempDir()
	for _, name := range []string{"engine-session-abc", ".nettx-journal-123", ".grant-epochs-9"} {
		if err := os.MkdirAll(filepath.Join(dir, name), 0o700); err != nil {
			t.Fatal(err)
		}
	}
	keep := filepath.Join(dir, "nettx-journal.json")
	if err := os.WriteFile(keep, []byte("{}"), 0o600); err != nil {
		t.Fatal(err)
	}
	removed, err := CleanCrashResidue(dir)
	if err != nil || len(removed) != 3 {
		t.Fatalf("removed=%v err=%v", removed, err)
	}
	if _, err := os.Stat(keep); err != nil {
		t.Fatal("journal (recovery input) must not be cleaned")
	}
}

// A mihomo line far beyond the cap must be truncated in the log
// and must not stop the pump draining later lines.
func TestPumpLogsCapsLongLinesAndKeepsDraining(t *testing.T) {
	var lines []string
	p := &MihomoProcess{Log: func(s string) { lines = append(lines, s) }}
	long := strings.Repeat("y", 200<<10)
	p.pumpLogs(strings.NewReader(long + "\nshort line\n"))
	if len(lines) != 2 {
		t.Fatalf("lines=%d want 2: %q", len(lines), lines)
	}
	if len(lines[0]) > maxMihomoLogLine+64 ||
		!strings.HasSuffix(lines[0], "…[truncated]") {
		t.Fatalf("long line not capped: %d bytes", len(lines[0]))
	}
	if lines[1] != "mihomo: short line" {
		t.Fatalf("second line lost: %q", lines[1])
	}
}
