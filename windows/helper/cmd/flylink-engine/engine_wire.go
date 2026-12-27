package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"runtime"
	"strings"

	"flylink/windows-helper/internal/engine"
	"flylink/windows-helper/internal/grant"
	"flylink/windows-helper/internal/nettx"
	"flylink/windows-helper/internal/provision"
	"flylink/windows-helper/internal/update"
	"flylink/windows-helper/internal/wintun"
)

// compositeTun dispatches by projection tun.mode: engine mode waits for
// Mihomo's TUN adapter; helper mode owns the Wintun session (refuses
// without a packet sink, which stock Mihomo cannot provide).
type compositeTun struct {
	engineDev *engine.EngineTunDevice
	helperDev *wintun.Device
	active    engine.TunDevice
}

func (c *compositeTun) Open(ctx context.Context, cfg engine.TunConfig) (int, error) {
	if cfg.Mode == "helper" {
		c.active = c.helperDev
	} else {
		c.active = c.engineDev
	}
	return c.active.Open(ctx, cfg)
}
func (c *compositeTun) Close() error {
	if c.active == nil {
		return nil
	}
	err := c.active.Close()
	c.active = nil
	return err
}
func (c *compositeTun) IfIndex() int {
	if c.active == nil {
		return 0
	}
	return c.active.IfIndex()
}

// controlledPaths are the only Mihomo/Wintun locations the helper
// will ever execute/load. They are derived from the install
// directory (FLYLINK_INSTALL_DIR, else the helper executable's own
// directory) with fixed basenames; IPC provisioning cannot supply
// paths, and env overrides must stay inside the install directory
// with the fixed basename. Arbitrary execution via provisioning is
// therefore impossible by construction.
type controlledPaths struct {
	installDir string
	mihomo     string
	wintunDLL  string
	// gui is the FlyLink.exe the update watchdog relaunches.
	// It is NOT installDir\FlyLink.exe in production: with no
	// FLYLINK_INSTALL_DIR, installDir is the Engine
	// subdirectory and the GUI sits one level up (see
	// deriveGuiPath).
	gui string
}

func resolveControlledPaths(cfg config) (controlledPaths, error) {
	dir := cfg.installDir
	if dir == "" {
		exe, err := os.Executable()
		if err != nil {
			return controlledPaths{}, fmt.Errorf("executable path: %w", err)
		}
		dir = filepath.Dir(exe)
	}
	absDir, err := filepath.Abs(dir)
	if err != nil {
		return controlledPaths{}, err
	}
	mihomoName := "mihomo"
	if runtime.GOOS == "windows" {
		mihomoName = "mihomo.exe"
	}
	cp := controlledPaths{
		installDir: absDir,
		mihomo:     filepath.Join(absDir, mihomoName),
		wintunDLL:  filepath.Join(absDir, "wintun.dll"),
		gui:        deriveGuiPath(absDir, nil),
	}
	if cfg.mihomoPath != "" {
		p, err := validateControlledOverride(cfg.mihomoPath, absDir,
			[]string{"mihomo.exe", "mihomo"})
		if err != nil {
			return controlledPaths{}, fmt.Errorf("FLYLINK_MIHOMO_PATH: %w", err)
		}
		cp.mihomo = p
	}
	if cfg.wintunDLL != "" {
		p, err := validateControlledOverride(cfg.wintunDLL, absDir,
			[]string{"wintun.dll"})
		if err != nil {
			return controlledPaths{}, fmt.Errorf("FLYLINK_WINTUN_DLL: %w", err)
		}
		cp.wintunDLL = p
	}
	return cp, nil
}

func validateControlledOverride(path, installDir string, basenames []string) (string, error) {
	if !filepath.IsAbs(path) {
		return "", fmt.Errorf("must be absolute")
	}
	abs, err := filepath.Abs(path)
	if err != nil {
		return "", err
	}
	base := strings.ToLower(filepath.Base(abs))
	ok := false
	for _, b := range basenames {
		if base == b {
			ok = true
		}
	}
	if !ok {
		return "", fmt.Errorf("basename must be one of %v", basenames)
	}
	rel, err := filepath.Rel(installDir, abs)
	if err != nil || rel == ".." || strings.HasPrefix(rel, ".."+string(filepath.Separator)) {
		return "", fmt.Errorf("must be under the install directory")
	}
	return abs, nil
}

// binariesReport is the provisionStatus/diagnostics presence report:
// booleans and hashes only, never client-supplied paths.
func (cp controlledPaths) binariesReport(cfg config) map[string]any {
	report := func(path, pin string) (bool, string, bool) {
		f, err := os.Open(path)
		if err != nil {
			return false, "", false
		}
		defer f.Close()
		h := sha256.New()
		if _, err := io.Copy(h, f); err != nil {
			return true, "", false
		}
		sum := hex.EncodeToString(h.Sum(nil))
		return true, sum, pin != "" && strings.EqualFold(sum, pin)
	}
	mPresent, mHash, mPinOK := report(cp.mihomo, cfg.mihomoSHA256)
	wPresent, wHash, wPinOK := report(cp.wintunDLL, cfg.wintunSHA256)
	return map[string]any{
		"mihomoPresent": mPresent, "mihomoSha256": mHash, "mihomoPinOk": mPinOK,
		"wintunPresent": wPresent, "wintunSha256": wHash, "wintunPinOk": wPinOK,
	}
}

// helperRuntime bundles the shared session manager and provisioner
// for one helper process (across pipe connections).
type helperRuntime struct {
	manager     *engine.Manager
	provisioner *provision.Provisioner
	paths       controlledPaths
	updater     *update.Service
}

// buildHelperRuntime assembles the session manager and provisioner.
//
// Configuration sources, in order:
//  1. Persisted provisioned state (state dir) — the production path.
//     The client provisions after device registration; the helper
//     fetches grant-keys itself and persists the pinned set.
//  2. Isolated-test env bootstrap (issuer/keys file/device) — only
//     when no persisted state exists, for CI/lucky isolation. A
//     later provision replaces it and persists.
//
// With neither, the manager exists but unconfigured: hello/status
// answer honestly, grant.challenge/engine.start refuse with
// GRANT_NOT_CONFIGURED, and helper.provision can configure it live
// (no restart, no env) — the installed-but-unregistered state.
func buildHelperRuntime(cfg config) (*helperRuntime, string) {
	paths, err := resolveControlledPaths(cfg)
	if err != nil {
		return nil, err.Error()
	}
	if cfg.grantKeysURL != "" {
		if err := provision.ValidateKeysURL(cfg.grantKeysURL); err != nil {
			return nil, "FLYLINK_GRANT_KEYS_URL: " + err.Error()
		}
	}
	if err := os.MkdirAll(cfg.stateDir, 0o700); err != nil {
		return nil, fmt.Sprintf("state dir: %v", err)
	}
	epochStore := grant.FileEpochStore{Path: filepath.Join(cfg.stateDir, "grant-epochs.json")}
	epochs, err := epochStore.Load()
	if err != nil {
		return nil, fmt.Sprintf("load epoch floors: %v", err)
	}
	// Manager/process logs must land in service.log too: a
	// LocalSystem service has no console, so stdout-only lines
	// (start failure category/detail, teardown residue) were lost
	// exactly when needed for diagnosis.
	logFn := func(s string) {
		s = engine.Redact(s)
		fmt.Println(s)
		serviceLog("%s", s)
	}
	mgr := engine.NewManager(engine.Deps{
		Epochs: epochStore,
		Process: func() engine.Process {
			return &engine.MihomoProcess{
				Path: paths.mihomo, PinnedSHA256: cfg.mihomoSHA256,
				StateDir: cfg.stateDir, Log: logFn,
			}
		},
		Tun: func() engine.TunDevice {
			return &compositeTun{
				engineDev: &engine.EngineTunDevice{},
				helperDev: &wintun.Device{
					DLLPath: paths.wintunDLL, PinnedSHA256: cfg.wintunSHA256,
					Log: logFn,
				},
			}
		},
		Backend:  platformBackend(logFn),
		Journal:  nettx.FileJournal{Path: filepath.Join(cfg.stateDir, "nettx-journal.json")},
		Discover: platformDiscover,
		Log:      logFn,
	})
	mgr.AllowKillSwitch = cfg.allowKillSwitch

	prov := &provision.Provisioner{
		Store:   provision.Store{Path: filepath.Join(cfg.stateDir, "provision.json")},
		Fetcher: provision.HTTPFetcher{URL: cfg.grantKeysURL},
		Log:     logFn,
		OnApply: func(st provision.State) error {
			verifier, err := st.Verifier()
			if err != nil {
				return err
			}
			verifier.RestoreEpochs(epochs)
			return mgr.Reconfigure(verifier)
		},
	}
	rt := &helperRuntime{manager: mgr, provisioner: prov, paths: paths}
	rt.updater = buildUpdater(cfg, rt)

	loaded, err := prov.LoadPersisted()
	if err != nil {
		return nil, fmt.Sprintf("load provisioned state: %v", err)
	}
	if loaded {
		return rt, ""
	}
	// Isolated-test bootstrap only; production provisions live.
	if cfg.grantIssuer != "" && cfg.grantKeysFile != "" &&
		cfg.deviceID != "" && cfg.deviceKeyID != "" {
		keysData, err := os.ReadFile(cfg.grantKeysFile)
		if err != nil {
			return nil, fmt.Sprintf("read grant keys file: %v", err)
		}
		keys, err := grant.ParseTrustedKeysJSON(keysData)
		if err != nil {
			return nil, err.Error()
		}
		verifier, err := grant.NewVerifier(grant.Config{
			Issuer: cfg.grantIssuer, Keys: keys,
			DeviceID: cfg.deviceID, DeviceKeyID: cfg.deviceKeyID,
			ConfigVersion: grant.PinnedConfigVersion,
		})
		if err != nil {
			return nil, err.Error()
		}
		verifier.RestoreEpochs(epochs)
		if err := mgr.Reconfigure(verifier); err != nil {
			return nil, err.Error()
		}
		return rt, "env bootstrap (isolated test only; provision replaces it)"
	}
	return rt, "not provisioned yet (client provisions after device registration)"
}

// startupRecover runs before the pipe accepts connections: revert any
// journaled route/DNS/kill-switch transaction left by a crashed
// helper, clean crash residue (engine session dirs, temp files) and a
// stale TUN adapter. Failure is recorded on the manager so
// engine.start refuses with RECOVERY_REQUIRED instead of piling new
// routes onto stranded ones; hello/status still answer honestly.
func startupRecover(cfg config, rt *helperRuntime) {
	if removed, err := engine.CleanCrashResidue(cfg.stateDir); err != nil {
		serviceLog("startup residue cleanup: %v", err)
	} else if len(removed) > 0 {
		serviceLog("startup residue cleaned: %v", removed)
	}
	journal := nettx.FileJournal{Path: filepath.Join(cfg.stateDir, "nettx-journal.json")}
	if backend := platformBackend(func(s string) { serviceLog("%s", s) }); backend == nil {
		serviceLog("startup nettx recover: skipped (non-Windows build)")
	} else if err := nettx.Recover(context.Background(), backend, journal); err != nil {
		serviceLog("startup nettx recover FAILED category=RECOVERY_REQUIRED detail=%v (engine.start will refuse)", err)
		if rt != nil {
			rt.manager.SetRecoveryError(err)
		}
	} else {
		serviceLog("startup nettx recover: clean (no stranded transaction)")
	}
	if rt != nil {
		if err := wintun.VerifyDLL(rt.paths.wintunDLL, cfg.wintunSHA256); err == nil {
			if err := wintun.CleanupStaleAdapter(rt.paths.wintunDLL, engine.DefaultTunName); err != nil {
				serviceLog("startup stale adapter cleanup: %v", err)
			}
		}
	}
}
