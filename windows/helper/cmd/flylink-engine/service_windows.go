//go:build windows

package main

import (
	"fmt"
	"os"
	"strings"
	"time"

	"flylink/windows-helper/internal/provision"

	"golang.org/x/sys/windows/registry"
	"golang.org/x/sys/windows/svc"
	"golang.org/x/sys/windows/svc/mgr"
)

// Windows Service form of the engine helper (privilege isolation stage):
// the helper runs as LocalSystem under SCM instead of as a user process,
// so a later stage can own Wintun/routes without a UAC prompt per
// connect. The pipe DACL still only admits SYSTEM + the one target user
// SID persisted at install time; running as SYSTEM does not widen who
// may talk to the pipe.
//
// Install/uninstall require an elevated shell (SCM enforces it); this
// binary never elevates itself. Nothing here installs or starts the
// service implicitly: only the explicit `service` verbs touch SCM.

func isWindowsService() bool {
	ok, err := svc.IsWindowsService()
	return err == nil && ok
}

type engineService struct{ cfg config }

func (e *engineService) Execute(_ []string, req <-chan svc.ChangeRequest, status chan<- svc.Status) (bool, uint32) {
	const accepted = svc.AcceptStop | svc.AcceptShutdown
	status <- svc.Status{State: svc.StartPending}
	stop := make(chan struct{})
	done := make(chan error, 1)
	go func() { done <- serveWithStop(e.cfg, stop) }()
	status <- svc.Status{State: svc.Running, Accepts: accepted}
	for {
		select {
		case err := <-done:
			if err != nil {
				fmt.Fprintf(os.Stderr, "serve: %v\n", err)
				return false, 1
			}
			return false, 0
		case c := <-req:
			switch c.Cmd {
			case svc.Interrogate:
				status <- c.CurrentStatus
			case svc.Stop, svc.Shutdown:
				status <- svc.Status{State: svc.StopPending}
				close(stop)
				<-done
				return false, 0
			default:
				fmt.Fprintf(os.Stderr, "unexpected service control %v\n", c.Cmd)
			}
		}
	}
}

func runAsService(cfg config) error {
	return svc.Run(serviceName, &engineService{cfg: cfg})
}

func runServiceVerb(verb string, cfg config) error {
	m, err := mgr.Connect()
	if err != nil {
		return fmt.Errorf("connect SCM (elevated shell required): %w", err)
	}
	defer m.Disconnect()
	switch verb {
	case "install":
		return installService(m, cfg)
	case "uninstall":
		return uninstallService(m)
	case "start", "stop", "status":
		s, err := m.OpenService(serviceName)
		if err != nil {
			return fmt.Errorf("open service %s (installed?): %w", serviceName, err)
		}
		defer s.Close()
		switch verb {
		case "start":
			if err := s.Start(); err != nil {
				return fmt.Errorf("start: %w", err)
			}
			fmt.Printf("%s start requested\n", serviceName)
		case "stop":
			if _, err := s.Control(svc.Stop); err != nil {
				return fmt.Errorf("stop: %w", err)
			}
			fmt.Printf("%s stop requested\n", serviceName)
		case "status":
			st, err := s.Query()
			if err != nil {
				return fmt.Errorf("query: %w", err)
			}
			fmt.Printf("%s state=%s pid=%d\n", serviceName, stateName(st.State), st.ProcessId)
		}
		return nil
	}
	return fmt.Errorf("unknown service verb %q", verb)
}

func installService(m *mgr.Mgr, cfg config) error {
	exe, err := os.Executable()
	if err != nil {
		return fmt.Errorf("executable path: %w", err)
	}
	s, err := m.CreateService(serviceName, exe, mgr.Config{
		DisplayName: serviceDisplayName,
		Description: serviceDescription,
		StartType:   mgr.StartAutomatic,
		// LocalSystem (default account): owns Wintun/routes in a later
		// stage without per-connect UAC. Pipe access stays DACL-bound.
	})
	if err != nil {
		return fmt.Errorf("create service (already installed? uninstall first): %w", err)
	}
	defer s.Close()
	// Persist validated config as the service Environment registry value;
	// roll the service back out if that fails so SCM never holds a
	// service that would start with the wrong pipe user SID.
	if err := writeServiceEnvironment(cfg); err != nil {
		_ = s.Delete()
		return err
	}
	// Restart on crash (engine must come back without user action);
	// failure count resets daily.
	actions := []mgr.RecoveryAction{
		{Type: mgr.ServiceRestart, Delay: 5 * time.Second},
		{Type: mgr.ServiceRestart, Delay: 15 * time.Second},
		{Type: mgr.ServiceRestart, Delay: 60 * time.Second},
	}
	if err := s.SetRecoveryActions(actions, 86400); err != nil {
		return fmt.Errorf("set recovery actions: %w", err)
	}
	fmt.Printf("%s installed (LocalSystem, automatic, pipe user SID %s); start with: flylink-engine service start\n",
		serviceName, cfg.userSID)
	return nil
}

// applyGrantKeysURL persists (or with --clear removes) the
// FLYLINK_GRANT_KEYS_URL entry in the FlyLinkEngine service
// Environment registry value, preserving other entries. The URL is
// validated with the same policy the fetcher enforces (https FlyLink
// domain or http loopback, fixed /api/desktop/grant-keys path), so
// the MSI property cannot point the helper at an arbitrary origin.
// Writing HKLM service config requires elevation, which the MSI
// deferred action (and any manual caller) must already have.
func applyGrantKeysURL(arg string) error {
	url := strings.TrimSpace(arg)
	if url == "--clear" {
		url = ""
	} else if err := provision.ValidateKeysURL(url); err != nil {
		return fmt.Errorf("%s: %w", grantKeysURLEnvKey, err)
	}
	key, err := registry.OpenKey(registry.LOCAL_MACHINE,
		`SYSTEM\CurrentControlSet\Services\`+serviceName,
		registry.QUERY_VALUE|registry.SET_VALUE)
	if err != nil {
		return fmt.Errorf("open service registry key (service installed?): %w", err)
	}
	defer key.Close()
	existing, _, err := key.GetStringsValue("Environment")
	if err != nil && err != registry.ErrNotExist {
		return fmt.Errorf("read service Environment: %w", err)
	}
	entries := mergeGrantKeysURLEnvironment(existing, url)
	if len(entries) == 0 {
		if err := key.DeleteValue("Environment"); err != nil &&
			err != registry.ErrNotExist {
			return fmt.Errorf("clear service Environment: %w", err)
		}
	} else if err := key.SetStringsValue("Environment", entries); err != nil {
		return fmt.Errorf("write service Environment: %w", err)
	}
	if url == "" {
		serviceLog("grant-keys override cleared from service Environment")
		fmt.Println("FLYLINK_GRANT_KEYS_URL cleared from FlyLinkEngine service Environment")
	} else {
		serviceLog("grant-keys override set in service Environment: %s", url)
		fmt.Printf("FLYLINK_GRANT_KEYS_URL=%s written to FlyLinkEngine service Environment\n", url)
	}
	return nil
}

func writeServiceEnvironment(cfg config) error {
	key, err := registry.OpenKey(registry.LOCAL_MACHINE,
		`SYSTEM\CurrentControlSet\Services\`+serviceName, registry.SET_VALUE)
	if err != nil {
		return fmt.Errorf("open service registry key: %w", err)
	}
	defer key.Close()
	entries := buildServiceEnvironment(cfg, os.Getenv)
	if err := key.SetStringsValue("Environment", entries); err != nil {
		return fmt.Errorf("write service Environment: %w", err)
	}
	return nil
}

func uninstallService(m *mgr.Mgr) error {
	s, err := m.OpenService(serviceName)
	if err != nil {
		return fmt.Errorf("open service %s (installed?): %w", serviceName, err)
	}
	defer s.Close()
	if st, err := s.Query(); err == nil && st.State != svc.Stopped {
		if _, err := s.Control(svc.Stop); err != nil {
			return fmt.Errorf("stop before uninstall: %w", err)
		}
		deadline := time.Now().Add(30 * time.Second)
		for {
			st, err := s.Query()
			if err != nil {
				return fmt.Errorf("query while stopping: %w", err)
			}
			if st.State == svc.Stopped {
				break
			}
			if time.Now().After(deadline) {
				return fmt.Errorf("service did not stop within 30s (state=%s); not deleted", stateName(st.State))
			}
			time.Sleep(250 * time.Millisecond)
		}
	}
	if err := s.Delete(); err != nil {
		return fmt.Errorf("delete service: %w", err)
	}
	fmt.Printf("%s uninstalled\n", serviceName)
	return nil
}

func stateName(state svc.State) string {
	switch state {
	case svc.Stopped:
		return "stopped"
	case svc.StartPending:
		return "start-pending"
	case svc.StopPending:
		return "stop-pending"
	case svc.Running:
		return "running"
	case svc.ContinuePending:
		return "continue-pending"
	case svc.PausePending:
		return "pause-pending"
	case svc.Paused:
		return "paused"
	default:
		return fmt.Sprintf("unknown(%d)", state)
	}
}

// ensureServiceRunning restarts the FlyLinkEngine service (or starts
// it when stopped) and waits until it reports Running. Run by the
// MSI as a deferred elevated action after StartServices: a major
// upgrade that left the old helper process serving (component
// unchanged, stop pending, recovery restart) would otherwise keep
// the old binary and its pipe DACL in front of the new GUI, which
// surfaced as IPC_UNAUTHORIZED on every connect. Restarting during
// install is safe: the GUI was already closed and any tunnel was
// already torn down by the upgrade.
func ensureServiceRunning() error {
	m, err := mgr.Connect()
	if err != nil {
		return fmt.Errorf("connect SCM (elevated shell required): %w", err)
	}
	defer m.Disconnect()
	s, err := m.OpenService(serviceName)
	if err != nil {
		return fmt.Errorf("open service %s (installed?): %w", serviceName, err)
	}
	defer s.Close()
	st, err := s.Query()
	if err != nil {
		return fmt.Errorf("query service: %w", err)
	}
	if st.State != svc.Stopped {
		if _, err := s.Control(svc.Stop); err != nil {
			return fmt.Errorf("stop for restart: %w", err)
		}
		if err := waitServiceState(s, svc.Stopped, 30*time.Second); err != nil {
			return err
		}
	}
	if err := s.Start(); err != nil {
		return fmt.Errorf("start: %w", err)
	}
	return waitServiceState(s, svc.Running, 30*time.Second)
}

func waitServiceState(s *mgr.Service, want svc.State, timeout time.Duration) error {
	deadline := time.Now().Add(timeout)
	for {
		st, err := s.Query()
		if err != nil {
			return fmt.Errorf("query while waiting for %s: %w", stateName(want), err)
		}
		if st.State == want {
			return nil
		}
		if time.Now().After(deadline) {
			return fmt.Errorf("service did not reach %s within %s (state=%s)",
				stateName(want), timeout, stateName(st.State))
		}
		time.Sleep(250 * time.Millisecond)
	}
}
