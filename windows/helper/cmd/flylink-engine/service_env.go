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
// environment-only so it cannot leak through process lists. The one
// exceptions are apply-grant-keys-url, whose single argument is the
// public grant-keys origin the MSI installer chose (not a secret),
// validated by provision.ValidateKeysURL before anything is
// written so argv cannot smuggle an arbitrary trust root, and
// capture-user-for, whose single argument is the MSI LogonUser
// account name resolved to a SID for the pipe DACL, and launch-gui,
// whose single argument is the installed FlyLink.exe path the MSI
// commit action starts as the interactive user after install.
var serviceVerbs = map[string]bool{
	"install":   true,
	"uninstall": true,
	"start":     true,
	"stop":      true,
	"status":    true,
	// MSI deferred custom action (impersonated): records the
	// installing user's SID for the LocalSystem service pipe DACL.
	"capture-user": true,
	"kill-gui":     true,
	// MSI deferred elevated action after StartServices: restart the
	// service so an upgrade never leaves the old helper binary /
	// stale pipe DACL serving the new GUI.
	"ensure-running": true,
}

// cliAction is a validated service verb plus its single argument
// (only apply-grant-keys-url and capture-user-for carry one).
type cliAction struct {
	verb string
	arg  string
	arg2 string
}

// parseArgs returns the zero action for the normal serve path
// (console or SCM-launched service, auto-detected), or a validated
// service verb.
func parseArgs(args []string) (cliAction, error) {
	if len(args) == 0 {
		return cliAction{}, nil
	}
	if len(args) == 2 && args[0] == "service" && serviceVerbs[args[1]] {
		return cliAction{verb: args[1]}, nil
	}
	if len(args) == 4 && args[0] == "service" && args[1] == "update-watch" &&
		args[2] != "" && args[3] != "" {
		return cliAction{verb: args[1], arg: args[2], arg2: args[3]}, nil
	}
	if len(args) == 3 && args[0] == "service" &&
		(args[1] == "apply-grant-keys-url" || args[1] == "capture-user-for" ||
			args[1] == "launch-gui") &&
		args[2] != "" {
		return cliAction{verb: args[1], arg: args[2]}, nil
	}
	// launch-gui with the MSI UILevel as second argument: the
	// commit action passes [UILevel] so the verb itself can
	// tell an interactive install (launch) from a silent one
	// (launch only when this install is the update watchdog's
	// msiexec -- see shouldLaunchGuiAfterInstall). Digits only;
	// anything else is rejected like any other stray arg.
	if len(args) == 4 && args[0] == "service" &&
		args[1] == "launch-gui" && args[2] != "" &&
		isAllDigits(args[3]) {
		return cliAction{verb: args[1], arg: args[2], arg2: args[3]}, nil
	}
	return cliAction{}, fmt.Errorf("usage: flylink-engine [service install|uninstall|start|stop|status|capture-user|kill-gui|ensure-running|capture-user-for <account>|apply-grant-keys-url <url|--clear>|launch-gui <FlyLink.exe path> [UILevel]] " +
		"(no other args; config is environment-only)")
}

func isAllDigits(s string) bool {
	if s == "" {
		return false
	}
	for _, r := range s {
		if r < '0' || r > '9' {
			return false
		}
	}
	return true
}

// grantKeysURLEnvKey is the service Environment entry the MSI
// property FLYLINK_GRANT_KEYS_URL lands in.
const grantKeysURLEnvKey = "FLYLINK_GRANT_KEYS_URL"

// mergeGrantKeysURLEnvironment returns the service Environment
// entries with the grant-keys override set to url (or removed when
// url is empty), preserving every other entry. Pure so the merge is
// unit-tested off Windows; the registry write is the thin shell.
func mergeGrantKeysURLEnvironment(existing []string, url string) []string {
	out := make([]string, 0, len(existing)+1)
	for _, entry := range existing {
		key, _, found := strings.Cut(entry, "=")
		if found && strings.EqualFold(key, grantKeysURLEnvKey) {
			continue
		}
		if strings.TrimSpace(entry) != "" {
			out = append(out, entry)
		}
	}
	if url != "" {
		out = append(out, grantKeysURLEnvKey+"="+url)
	}
	sort.Strings(out)
	return out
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
