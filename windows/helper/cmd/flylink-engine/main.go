// flylink-engine: formal Windows engine helper (Named Pipe IPC-01 server).
//
// Scope of this build: real pipe with DACL, client identity collection,
// hello/session/status/config-upload dispatch, honest DISCONNECTED state.
// The engine itself (Wintun session, routes/DNS, grant verification
// against BE-GRANT-01) is not wired yet; engine.start is refused, never
// simulated. It runs as a console process for development or as the
// FlyLinkEngine Windows Service (LocalSystem) via the fixed
// `service install|uninstall|start|stop|status` verbs / SCM launch;
// restricted-token engine process and code signing are later stages /
// release gates — see windows/README.md.
//
// Configuration is environment-only (never argv: config/grant must not
// leak through process lists):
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
	verb, err := parseArgs(os.Args[1:])
	if err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(2)
	}
	cfg, err := loadConfig()
	if err != nil {
		fmt.Fprintln(os.Stderr, "config:", err)
		os.Exit(2)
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
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}
