package engine

import (
	"bufio"
	"context"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"time"
)

// MihomoProcess supervises one Mihomo subprocess.
//
//   - Binary: explicit path from helper configuration only (never PATH
//     search, never committed to the repo). Required SHA-256 pin is
//     verified before every start; record source/version/hash when
//     provisioning the isolated test binary (docs/HELPER-SESSION.md).
//   - Config: delivered over stdin (`-f -`), never written to disk and
//     never in argv. Controller address/secret are passed via
//     CLASH_OVERRIDE_* environment, not argv, so they do not show in
//     process lists.
//   - Home dir: a per-session directory under the helper state dir,
//     removed on Stop; stale ones are cleaned at helper startup
//     (crash residue). Mihomo may write cache files there, so it is
//     treated as sensitive and deleted, not archived.
//   - Logs: stdout/stderr lines are redacted before reaching Log.
type MihomoProcess struct {
	Path         string       // absolute path to mihomo binary
	PinnedSHA256 string       // required lowercase hex pin (fail-closed)
	StateDir     string       // parent for the per-session home dir
	Log          func(string) // must be safe for concurrent use
	// ExtraEnv is for tests (fake engine); production leaves it nil.
	ExtraEnv []string
	// Args overrides the argument list (tests only).
	Args []string

	mu      sync.Mutex
	cmd     *exec.Cmd
	doneCh  chan struct{}
	exitErr error
	homeDir string
	ctrl    string
	secret  string
	version string
	exited  bool
}

func (p *MihomoProcess) logf(format string, args ...any) {
	if p.Log != nil {
		p.Log(Redact(fmt.Sprintf(format, args...), p.secret))
	}
}

// VerifyBinary checks existence and the required hash pin without
// starting anything. No pin configured is a refusal, never a pass:
// the unified MSI compiles the pin in (pins.go), so an empty pin
// means a misconfigured build/install and must not execute.
func (p *MihomoProcess) VerifyBinary() error {
	if p.Path == "" {
		return failf(CatBinaryMissing, "mihomo path not configured (FLYLINK_MIHOMO_PATH)")
	}
	f, err := os.Open(p.Path)
	if err != nil {
		return failf(CatBinaryMissing, "%s: %v", p.Path, err)
	}
	defer f.Close()
	if p.PinnedSHA256 == "" {
		return failf(CatBinaryHash, "no SHA-256 pin configured for %s (fail-closed)", p.Path)
	}
	h := sha256.New()
	if _, err := io.Copy(h, f); err != nil {
		return failf(CatBinaryHash, "hash %s: %v", p.Path, err)
	}
	got := hex.EncodeToString(h.Sum(nil))
	if !strings.EqualFold(got, p.PinnedSHA256) {
		return failf(CatBinaryHash, "%s sha256=%s pinned=%s", p.Path, got, p.PinnedSHA256)
	}
	return nil
}

func freeLoopbackPort() (int, error) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return 0, err
	}
	defer ln.Close()
	return ln.Addr().(*net.TCPAddr).Port, nil
}

func (p *MihomoProcess) Start(ctx context.Context, config []byte) error {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.cmd != nil && !p.exited {
		return failf(CatStartFailed, "process already running")
	}
	if err := p.VerifyBinary(); err != nil {
		return err
	}
	port, err := freeLoopbackPort()
	if err != nil {
		return failf(CatStartFailed, "controller port: %v", err)
	}
	var secretBytes [24]byte
	if _, err := rand.Read(secretBytes[:]); err != nil {
		return failf(CatStartFailed, "controller secret: %v", err)
	}
	p.secret = hex.EncodeToString(secretBytes[:])
	p.ctrl = fmt.Sprintf("127.0.0.1:%d", port)

	home := p.StateDir
	if home == "" {
		home = os.TempDir()
	}
	if err := os.MkdirAll(home, 0o700); err != nil {
		return failf(CatStartFailed, "state dir: %v", err)
	}
	sessionDir, err := os.MkdirTemp(home, SessionDirPrefix+"*")
	if err != nil {
		return failf(CatStartFailed, "session dir: %v", err)
	}
	p.homeDir = sessionDir

	args := p.Args
	if args == nil {
		args = []string{"-d", sessionDir, "-f", "-"}
	}
	cmd := exec.Command(p.Path, args...)
	hideChildWindow(cmd)
	cmd.Dir = sessionDir
	cmd.Env = append(os.Environ(),
		"CLASH_OVERRIDE_EXTERNAL_CONTROLLER="+p.ctrl,
		"CLASH_OVERRIDE_SECRET="+p.secret,
	)
	cmd.Env = append(cmd.Env, p.ExtraEnv...)
	stdin, err := cmd.StdinPipe()
	if err != nil {
		return failf(CatStartFailed, "stdin pipe: %v", err)
	}
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		return failf(CatStartFailed, "stdout pipe: %v", err)
	}
	stderr, err := cmd.StderrPipe()
	if err != nil {
		return failf(CatStartFailed, "stderr pipe: %v", err)
	}
	if err := cmd.Start(); err != nil {
		os.RemoveAll(sessionDir)
		return failf(CatStartFailed, "exec %s: %v", p.Path, err)
	}
	p.cmd = cmd
	p.exited = false
	p.doneCh = make(chan struct{})
	p.exitErr = nil
	go p.pumpLogs(stdout)
	go p.pumpLogs(stderr)
	doneCh := p.doneCh
	go func() {
		err := cmd.Wait()
		p.mu.Lock()
		p.exited = true
		p.exitErr = err
		p.mu.Unlock()
		close(doneCh)
	}()
	// Deliver config over stdin, then close: Mihomo reads it fully at
	// startup (`-f -`). Config never touches disk or argv.
	go func() {
		_, _ = stdin.Write(config)
		_ = stdin.Close()
	}()
	p.logf("mihomo started pid=%d controller=%s", cmd.Process.Pid, p.ctrl)
	return nil
}

// pumpLogs drains one mihomo output stream into the redacted
// service log. Lines are capped at maxMihomoLogLine bytes
// (v0.1.13): the old bufio.Scanner buffered up to 1 MiB per
// stream and stopped draining entirely on a longer line, which
// would eventually block mihomo on a full stdout pipe. This
// reader keeps draining no matter how long a line is, retains
// only the capped prefix for the log, and marks truncation.
const maxMihomoLogLine = 8 << 10

func (p *MihomoProcess) pumpLogs(r io.Reader) {
	br := bufio.NewReaderSize(r, 32<<10)
	var line []byte
	truncated := false
	flush := func() {
		if len(line) == 0 && !truncated {
			return
		}
		suffix := ""
		if truncated {
			suffix = " …[truncated]"
		}
		p.logf("mihomo: %s%s", strings.TrimRight(string(line), "\r"), suffix)
		line = line[:0]
		truncated = false
	}
	for {
		chunk, err := br.ReadSlice('\n')
		if len(chunk) > 0 {
			body := chunk
			complete := body[len(body)-1] == '\n'
			if complete {
				body = body[:len(body)-1]
			}
			if room := maxMihomoLogLine - len(line); room > 0 {
				if len(body) > room {
					line = append(line, body[:room]...)
					truncated = true
				} else {
					line = append(line, body...)
				}
			} else if len(body) > 0 {
				truncated = true
			}
			if complete {
				flush()
			}
		}
		if err != nil {
			if err == bufio.ErrBufferFull {
				continue
			}
			flush()
			return
		}
	}
}

// Healthy polls the external controller /version with the per-session
// secret until it answers, the process exits, or ctx ends.
func (p *MihomoProcess) Healthy(ctx context.Context) error {
	p.mu.Lock()
	ctrl, secret, doneCh := p.ctrl, p.secret, p.doneCh
	p.mu.Unlock()
	if ctrl == "" {
		return failf(CatHealthFailed, "process not started")
	}
	client := &http.Client{Timeout: 2 * time.Second}
	ticker := time.NewTicker(150 * time.Millisecond)
	defer ticker.Stop()
	for {
		req, _ := http.NewRequestWithContext(ctx, http.MethodGet, "http://"+ctrl+"/version", nil)
		req.Header.Set("Authorization", "Bearer "+secret)
		resp, err := client.Do(req)
		if err == nil {
			body, _ := io.ReadAll(io.LimitReader(resp.Body, 64<<10))
			resp.Body.Close()
			if resp.StatusCode == http.StatusOK {
				var v struct {
					Version string `json:"version"`
				}
				_ = json.Unmarshal(body, &v)
				p.mu.Lock()
				p.version = v.Version
				p.mu.Unlock()
				return nil
			}
		}
		select {
		case <-ctx.Done():
			return failf(CatHealthFailed, "controller %s not answering: %v", ctrl, ctx.Err())
		case <-doneCh:
			p.mu.Lock()
			exitErr := p.exitErr
			p.mu.Unlock()
			return failf(CatHealthFailed, "engine exited before healthy: %v", exitErr)
		case <-ticker.C:
		}
	}
}

// Wait delivers the exit error; safe for multiple waiters (health
// check, crash watcher, Stop) because completion is broadcast.
func (p *MihomoProcess) Wait() <-chan error {
	p.mu.Lock()
	doneCh := p.doneCh
	p.mu.Unlock()
	ch := make(chan error, 1)
	if doneCh == nil {
		ch <- failf(CatStartFailed, "process not started")
		return ch
	}
	go func() {
		<-doneCh
		p.mu.Lock()
		ch <- p.exitErr
		p.mu.Unlock()
	}()
	return ch
}

// Stop kills the process (Mihomo has no graceful stdin shutdown),
// waits for exit, and removes the per-session home dir.
func (p *MihomoProcess) Stop(ctx context.Context) error {
	p.mu.Lock()
	cmd, doneCh, home := p.cmd, p.doneCh, p.homeDir
	p.mu.Unlock()
	var err error
	if cmd != nil && cmd.Process != nil {
		select {
		case <-doneCh:
			// Already exited.
		default:
			_ = cmd.Process.Kill()
			select {
			case <-doneCh:
			case <-ctx.Done():
				err = failf(CatStartFailed, "engine did not die: %v", ctx.Err())
			case <-time.After(5 * time.Second):
				err = failf(CatStartFailed, "engine did not die within 5s")
			}
		}
	}
	if home != "" {
		if rerr := os.RemoveAll(home); rerr != nil && err == nil {
			err = failf(CatStartFailed, "remove session dir: %v", rerr)
		}
	}
	p.mu.Lock()
	p.cmd = nil
	p.homeDir = ""
	p.secret = ""
	p.mu.Unlock()
	return err
}

func (p *MihomoProcess) PID() int {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.cmd == nil || p.cmd.Process == nil {
		return 0
	}
	return p.cmd.Process.Pid
}

func (p *MihomoProcess) Version() string {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.version
}

// SessionDirPrefix names per-session engine home dirs in the state dir.
const SessionDirPrefix = "engine-session-"

// CleanCrashResidue removes stale per-session engine dirs and any
// config-shaped residue from the state directory at helper startup.
// It never touches the nettx journal or epoch store (those are the
// recovery inputs, handled by nettx.Recover).
func CleanCrashResidue(stateDir string) (removed []string, err error) {
	entries, err := os.ReadDir(stateDir)
	if err != nil {
		if os.IsNotExist(err) {
			return nil, nil
		}
		return nil, err
	}
	for _, e := range entries {
		name := e.Name()
		if strings.HasPrefix(name, SessionDirPrefix) ||
			strings.HasPrefix(name, ".nettx-journal-") ||
			strings.HasPrefix(name, ".grant-epochs-") {
			if err := os.RemoveAll(filepath.Join(stateDir, name)); err != nil {
				return removed, err
			}
			removed = append(removed, name)
		}
	}
	return removed, nil
}
