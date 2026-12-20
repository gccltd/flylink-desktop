package main

import (
	"fmt"
	"sort"
	"strings"
)

// Service identity (single instance per machine).
const (
	serviceName        = "FlyLinkEngine"
	serviceDisplayName = "FlyLink Engine"
	serviceDescription = "FlyLink privileged engine helper (Named Pipe IPC, Wintun). " +
		"Installed by the FlyLink desktop app; do not start manually."
)

// serviceVerbs are the only argv this binary accepts. They are fixed
// control verbs, never configuration: config/grant material stays
// environment-only so it cannot leak through process lists.
var serviceVerbs = map[string]bool{
	"install":   true,
	"uninstall": true,
	"start":     true,
	"stop":      true,
	"status":    true,
	// MSI immediate custom action (impersonated): records the
	// installing user's SID for the LocalSystem service pipe DACL.
	"capture-user": true,
}

// parseArgs returns "" for the normal serve path (console or SCM-launched
// service, auto-detected), or a validated service verb.
func parseArgs(args []string) (string, error) {
	if len(args) == 0 {
		return "", nil
	}
	if len(args) == 2 && args[0] == "service" && serviceVerbs[args[1]] {
		return args[1], nil
	}
	return "", fmt.Errorf("usage: flylink-engine [service install|uninstall|start|stop|status|capture-user] " +
		"(no other args; config is environment-only)")
}

// persistedEnvKeys is the whitelist copied from the installer's
// environment into the service registry Environment value, so the
// LocalSystem service process sees the same configuration the installer
// validated. FLYLINK_PIPE_ALLOW_NETWORK_LOGON is deliberately absent:
// it is a dev/CI allowance and must never become production posture.
var persistedEnvKeys = []string{
	"FLYLINK_PIPE_NAME",
	"FLYLINK_REQUIRE_CLIENT_IDENTITY",
	"FLYLINK_INSTALL_DIR",
	"FLYLINK_EXPECTED_SIGNER",
	"FLYLINK_EXPECTED_SESSION",
	// Grant-keys origin override + controlled binary paths/pins and
	// state dir (no secrets). Provisioned issuer/keys/device persist
	// in the state dir, not the registry. The isolated-test bootstrap
	// env (issuer/keys file/device) is deliberately NOT persisted:
	// a production service must provision, never bootstrap from env.
	// The kill-switch gate persists only if the installer explicitly
	// set it after isolated verification; absent means off.
	"FLYLINK_GRANT_KEYS_URL",
	"FLYLINK_MIHOMO_PATH",
	"FLYLINK_MIHOMO_SHA256",
	"FLYLINK_WINTUN_DLL",
	"FLYLINK_WINTUN_SHA256",
	"FLYLINK_STATE_DIR",
	"FLYLINK_ALLOW_KILL_SWITCH",
}

// buildServiceEnvironment renders KEY=VALUE entries for the service
// registry Environment multi-string. The pipe user SID is always
// persisted explicitly: under LocalSystem, "current user" would resolve
// to SYSTEM and the DACL would lock the real user out.
func buildServiceEnvironment(cfg config, getenv func(string) string) []string {
	entries := []string{"FLYLINK_PIPE_USER_SID=" + cfg.userSID}
	for _, key := range persistedEnvKeys {
		if v := strings.TrimSpace(getenv(key)); v != "" {
			entries = append(entries, key+"="+v)
		}
	}
	sort.Strings(entries[1:])
	return entries
}
