// flylink-engine: formal Windows engine helper (Named Pipe IPC-01 server).
//
// Scope of this build: real pipe with DACL, client identity collection,
// hello/session/status/config-upload dispatch, and the real tunnel
// session (Grant nine-step verification, Mihomo subprocess, TUN,
// route/DNS/kill-switch transaction) when grant/engine configuration
// is present; without it engine.start refuses with
// GRANT_NOT_CONFIGURED, never simulated. All WFP (kill switch and
// the always-on DNS leak guard) stays gated on unless
// FLYLINK_ALLOW_KILL_SWITCH=0, the ops emergency off switch: with
// =0 no WFP is installed, the DNS guard is explicitly unarmed
// (logged, status dnsGuardArmed=false), and a projection asking
// for the kill switch is refused. It runs as a console process for development or as the
// FlyLinkEngine Windows Service (LocalSystem) via the fixed
// `service install|uninstall|start|stop|status` verbs / SCM launch;
// restricted-token engine process and code signing are later stages /
// release gates — see windows/README.md.
//
// Grant/engine configuration is provisioned after device
// registration over the pipe (helper.provision; the helper fetches
// grant-keys itself and persists the pinned set in its state dir —
// see docs/BE-GRANT-PROVISIONING.md). Environment remains only for
// install-time posture and isolated-test bootstrap (never argv:
// config/grant must not leak through process lists):
//
//	FLYLINK_PIPE_NAME                  pipe name (default flylink-engine-v1)
//	FLYLINK_PIPE_USER_SID              DACL target user (default: current user)
//	FLYLINK_REQUIRE_CLIENT_IDENTITY=1  enforce full Authorize() matrix
//	FLYLINK_PIPE_ALLOW_NETWORK_LOGON=1 dev/CI only: drop the DACL NETWORK
//	                                   deny (SSH/CI client tokens carry the
//	                                   NETWORK group); never in production
//	FLYLINK_INSTALL_DIR                expected client image directory
//	FLYLINK_EXPECTED_SIGNER            expected client signer
//	FLYLINK_EXPECTED_SESSION           expected client session id
//	FLYLINK_GRANT_KEYS_URL             grant-keys origin override
//	                                   (installer-only; https FlyLink
//	                                   domain or http loopback tests;
//	                                   MSI property of the same name
//	                                   writes it into the service
//	                                   Environment via the deferred
//	                                   apply-grant-keys-url action)
//	FLYLINK_GRANT_ISSUER               isolated-test bootstrap only
//	FLYLINK_GRANT_KEYS_FILE            isolated-test bootstrap only
//	FLYLINK_DEVICE_ID / _DEVICE_KEY_ID isolated-test bootstrap only
//	FLYLINK_MIHOMO_PATH                controlled-path override:
//	                                   absolute, basename mihomo(.exe),
//	                                   under FLYLINK_INSTALL_DIR
//	FLYLINK_MIHOMO_SHA256              binary hash pin
//	FLYLINK_WINTUN_DLL                 controlled-path override:
//	                                   absolute, basename wintun.dll,
//	                                   under FLYLINK_INSTALL_DIR
//	FLYLINK_WINTUN_SHA256              wintun.dll hash pin
//	FLYLINK_STATE_DIR                  journal/epochs/session state dir
//	FLYLINK_ALLOW_KILL_SWITCH=0        disable ALL WFP (kill switch + DNS guard)
package main

import (
	"fmt"
	"os"
	"os/user"
	"regexp"
	"strconv"

	"flylink/windows-helper/internal/ipc"
)

var pipeNameRe = regexp.MustCompile(`^[A-Za-z0-9._-]{1,64}$`)

type config struct {
	grantIssuer       string
	grantKeysFile     string
	deviceID          string
	deviceKeyID       string
	grantKeysURL      string
	mihomoPath        string
	mihomoSHA256      string
	wintunDLL         string
	wintunSHA256      string
	stateDir          string
	allowKillSwitch   bool
	pipeName          string
	userSID           string
	sddl              string
	requireIdentity   bool
	allowNetworkLogon bool
	installDir        string
	expectedSigner    string
	expectedSession   int
}

func loadConfig() (config, error) {
	var c config
	c.pipeName = os.Getenv("FLYLINK_PIPE_NAME")
	if c.pipeName == "" {
		c.pipeName = ipc.DefaultPipeName
	}
	if !pipeNameRe.MatchString(c.pipeName) {
		return c, fmt.Errorf("invalid FLYLINK_PIPE_NAME %q", c.pipeName)
	}
	c.userSID = os.Getenv("FLYLINK_PIPE_USER_SID")
	if u, err := user.Current(); err == nil && u.Uid == "S-1-5-18" {
		// LocalSystem service: the MSI capture file is fresher than
		// any FLYLINK_PIPE_USER_SID persisted in the service
		// Environment by an older manual/isolated install. A stale
		// env SID binds the pipe DACL to the wrong account and the
		// GUI is rejected on every connect (IPC_UNAUTHORIZED with
		// no way to self-heal), so the captured installing user
		// wins whenever it exists.
		if sid := readInstallUserSID(); sid != "" {
			c.userSID = sid
		}
	}
	if c.userSID == "" {
		u, err := user.Current()
		if err != nil {
			return c, fmt.Errorf("current user: %w", err)
		}
		c.userSID = u.Uid // on Windows this is the user SID
	}
	if !ipc.ValidSID(c.userSID) {
		return c, fmt.Errorf("invalid pipe user SID %q", c.userSID)
	}
	c.allowNetworkLogon = os.Getenv("FLYLINK_PIPE_ALLOW_NETWORK_LOGON") == "1"
	c.sddl = ipc.PipeSDDLWithOptions(c.userSID, !c.allowNetworkLogon)
	if err := ipc.ValidateSDDLWithOptions(c.sddl, c.userSID, !c.allowNetworkLogon); err != nil {
		return c, err
	}
	c.grantIssuer = os.Getenv("FLYLINK_GRANT_ISSUER")
	c.grantKeysFile = os.Getenv("FLYLINK_GRANT_KEYS_FILE")
	c.deviceID = os.Getenv("FLYLINK_DEVICE_ID")
	c.deviceKeyID = os.Getenv("FLYLINK_DEVICE_KEY_ID")
	c.grantKeysURL = os.Getenv("FLYLINK_GRANT_KEYS_URL")
	c.mihomoPath = os.Getenv("FLYLINK_MIHOMO_PATH")
	c.mihomoSHA256 = os.Getenv("FLYLINK_MIHOMO_SHA256")
	if c.mihomoSHA256 == "" {
		c.mihomoSHA256 = defaultMihomoSHA256
	}
	c.wintunDLL = os.Getenv("FLYLINK_WINTUN_DLL")
	c.wintunSHA256 = os.Getenv("FLYLINK_WINTUN_SHA256")
	if c.wintunSHA256 == "" {
		c.wintunSHA256 = defaultWintunSHA256
	}
	c.stateDir = os.Getenv("FLYLINK_STATE_DIR")
	if c.stateDir == "" {
		if pd := os.Getenv("ProgramData"); pd != "" {
			c.stateDir = pd + `\FlyLinkEngine`
		} else {
			c.stateDir = os.TempDir() + "/flylink-engine-state"
		}
	}
	c.allowKillSwitch = os.Getenv("FLYLINK_ALLOW_KILL_SWITCH") != "0"
	c.requireIdentity = os.Getenv("FLYLINK_REQUIRE_CLIENT_IDENTITY") == "1"
	c.installDir = os.Getenv("FLYLINK_INSTALL_DIR")
	c.expectedSigner = os.Getenv("FLYLINK_EXPECTED_SIGNER")
	if v := os.Getenv("FLYLINK_EXPECTED_SESSION"); v != "" {
		n, err := strconv.Atoi(v)
		if err != nil {
			return c, fmt.Errorf("invalid FLYLINK_EXPECTED_SESSION %q", v)
		}
		c.expectedSession = n
	}
	return c, nil
}

func main() {
	serviceLog("main entered args=%v", os.Args[1:])
	defer func() {
		if r := recover(); r != nil {
			serviceLog("panic: %v", r)
			panic(r)
		}
	}()
	action, err := parseArgs(os.Args[1:])
	verb := action.verb
	if err == nil && (verb == "capture-user" || verb == "capture-user-for") {
		// MSI custom actions, both Return="ignore": a capture
		// failure must never roll the install back (1722).
		var capErr error
		if verb == "capture-user" {
			capErr = captureInstallUser()
		} else {
			capErr = captureInstallUserFor(action.arg)
		}
		if capErr != nil {
			serviceLog("%s error: %v", verb, capErr)
			fmt.Fprintln(os.Stderr, capErr)
			os.Exit(1)
		}
		return
	}
	if err == nil && verb == "kill-gui" {
		killGui()
		return
	}
	if err == nil && verb == "launch-gui" {
		// MSI commit action after InstallFinalize (manual install
		// and capsule update): start the main window as the
		// interactive ordinary user, foreground. Return="ignore"
		// in the MSI, so a launch failure never rolls the
		// install back; log the outcome either way.
		if err := launchGuiAfterInstall(action.arg, action.arg2); err != nil {
			serviceLog("launch-gui error: %v", err)
			fmt.Fprintln(os.Stderr, err)
			os.Exit(1)
		}
		return
	}
	if err == nil && verb == "update-watch" {
		if err := runUpdateWatchdog(action.arg, action.arg2); err != nil {
			serviceLog("update-watch error: %v", err)
			os.Exit(1)
		}
		return
	}
	if err == nil && verb == "ensure-running" {
		// MSI deferred elevated action: restart/start the service
		// so the new helper binary and freshly captured install
		// user take effect. Best-effort by MSI contract
		// (Return="ignore"); log the outcome either way.
		if err := ensureServiceRunning(); err != nil {
			serviceLog("ensure-running error: %v", err)
			fmt.Fprintln(os.Stderr, err)
			os.Exit(1)
		}
		serviceLog("ensure-running: service running")
		return
	}
	if err == nil && verb == "apply-grant-keys-url" {
		// MSI deferred custom action (elevated, not impersonated):
		// validate + persist the installer's grant-keys override
		// into the service Environment before StartServices. An
		// invalid origin fails the install (Return="check") rather
		// than leaving a service pointed at an untrusted origin.
		if err := applyGrantKeysURL(action.arg); err != nil {
			serviceLog("apply-grant-keys-url error: %v", err)
			fmt.Fprintln(os.Stderr, err)
			os.Exit(1)
		}
		return
	}
	if err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(2)
	}
	cfg, err := loadConfig()
	if err != nil {
		serviceLog("config error: %v", err)
		fmt.Fprintln(os.Stderr, "config:", err)
		os.Exit(2)
	}
	if verb != "" || isWindowsService() {
		serviceLog("start verb=%q service=%v pipe=%s userSID=%s stateDir=%s",
			verb, isWindowsService(), cfg.pipeName, cfg.userSID, cfg.stateDir)
	}
	switch {
	case verb != "":
		err = runServiceVerb(verb, cfg)
	case isWindowsService():
		err = runAsService(cfg)
	default:
		err = serve(cfg)
	}
	if err != nil {
		serviceLog("exit error: %v", err)
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}
