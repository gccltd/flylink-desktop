package main

import (
	"context"
	"fmt"
	"os"
	"path/filepath"

	"flylink/windows-helper/internal/engine"
	"flylink/windows-helper/internal/grant"
	"flylink/windows-helper/internal/nettx"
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

// buildEngineManager assembles the session manager from helper
// configuration. If grant configuration is incomplete it returns nil
// plus the reason: the helper still serves hello/status honestly and
// engine.start refuses with GRANT_NOT_CONFIGURED. It never invents a
// test issuer/key/device.
func buildEngineManager(cfg config) (*engine.Manager, string) {
	if cfg.grantIssuer == "" || cfg.grantKeysFile == "" || cfg.deviceID == "" || cfg.deviceKeyID == "" {
		return nil, "grant issuer/keys/device not configured " +
			"(FLYLINK_GRANT_ISSUER, FLYLINK_GRANT_KEYS_FILE, FLYLINK_DEVICE_ID, FLYLINK_DEVICE_KEY_ID)"
	}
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
		ConfigVersion: cfg.configVersion,
	})
	if err != nil {
		return nil, err.Error()
	}
	if err := os.MkdirAll(cfg.stateDir, 0o700); err != nil {
		return nil, fmt.Sprintf("state dir: %v", err)
	}
	epochStore := grant.FileEpochStore{Path: filepath.Join(cfg.stateDir, "grant-epochs.json")}
	if epochs, err := epochStore.Load(); err == nil {
		verifier.RestoreEpochs(epochs)
	} else {
		return nil, fmt.Sprintf("load epoch floors: %v", err)
	}
	logFn := func(s string) { fmt.Println(engine.Redact(s)) }
	mgr := engine.NewManager(engine.Deps{
		Verifier: verifier,
		Epochs:   epochStore,
		Process: func() engine.Process {
			return &engine.MihomoProcess{
				Path: cfg.mihomoPath, PinnedSHA256: cfg.mihomoSHA256,
				StateDir: cfg.stateDir, Log: logFn,
			}
		},
		Tun: func() engine.TunDevice {
			return &compositeTun{
				engineDev: &engine.EngineTunDevice{},
				helperDev: &wintun.Device{DLLPath: cfg.wintunDLL, Log: logFn},
			}
		},
		Backend:  platformBackend(),
		Journal:  nettx.FileJournal{Path: filepath.Join(cfg.stateDir, "nettx-journal.json")},
		Discover: platformDiscover,
		Log:      logFn,
	})
	mgr.AllowKillSwitch = cfg.allowKillSwitch
	return mgr, ""
}

// startupRecover runs before the pipe accepts connections: revert any
// journaled route/DNS/kill-switch transaction left by a crashed
// helper, clean crash residue (engine session dirs, temp files) and a
// stale TUN adapter. Failure is recorded on the manager so
// engine.start refuses with RECOVERY_REQUIRED instead of piling new
// routes onto stranded ones; hello/status still answer honestly.
func startupRecover(cfg config, mgr *engine.Manager) {
	if removed, err := engine.CleanCrashResidue(cfg.stateDir); err != nil {
		fmt.Printf("startup residue cleanup: %v\n", err)
	} else if len(removed) > 0 {
		fmt.Printf("startup residue cleaned: %v\n", removed)
	}
	journal := nettx.FileJournal{Path: filepath.Join(cfg.stateDir, "nettx-journal.json")}
	if backend := platformBackend(); backend == nil {
		fmt.Println("startup nettx recover: skipped (non-Windows build)")
	} else if err := nettx.Recover(context.Background(), backend, journal); err != nil {
		fmt.Printf("startup nettx recover FAILED: %v (engine.start will refuse)\n", err)
		if mgr != nil {
			mgr.SetRecoveryError(err)
		}
	} else {
		fmt.Println("startup nettx recover: clean (no stranded transaction)")
	}
	if cfg.wintunDLL != "" {
		if err := wintun.CleanupStaleAdapter(cfg.wintunDLL, engine.DefaultTunName); err != nil {
			fmt.Printf("startup stale adapter cleanup: %v\n", err)
		}
	}
}
