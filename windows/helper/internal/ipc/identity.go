package ipc

import (
	"fmt"
	"strings"
)

// Identity is what the Windows layer supplies about the pipe client
// (SID/PID+creation time/session/integrity/image/signer), collected in
// pipe_windows.go via GetNamedPipeClientProcessId + process token.
// Deciding on it is pure logic and unit-tested on every platform.
type Identity struct {
	SID                string
	PID                int
	ProcCreateUnixNano int64
	SessionID          int
	Integrity          string // Low|Medium|High|System
	NetworkLogon       bool
	ImagePath          string
	Signer             string
	HashOK             bool
}

// Authorize is the full service-posture check (nine-item #2, helper side):
// the client must be the expected interactive user, in the expected
// session, at Medium integrity or above, running the signed image from
// the install directory. Path alone never suffices.
//
// Enforcement staging: SID binding (client SID == pipe DACL user SID) is
// always enforced by the transport. Image/signer enforcement requires
// code signing, which is a release gate; until signed builds exist the
// transport only enforces Authorize when FLYLINK_REQUIRE_CLIENT_IDENTITY=1
// (service install will set it). Dev-mode allowance is logged, never
// silent, and must not be described as production posture.
func (i Identity) Authorize(installDir, wantSigner, wantSID string, wantSession int) string {
	switch {
	case i.SID == "" || i.PID <= 0 || i.ProcCreateUnixNano == 0:
		return "IPC_UNAUTHORIZED"
	case wantSID != "" && i.SID != wantSID:
		return "IPC_UNAUTHORIZED"
	case i.NetworkLogon:
		return "IPC_UNAUTHORIZED"
	case i.SessionID != wantSession:
		return "IPC_UNAUTHORIZED"
	case i.Integrity == "Low" || i.Integrity == "":
		return "IPC_UNAUTHORIZED"
	case installDir == "" ||
		!strings.HasPrefix(strings.ToLower(i.ImagePath), strings.ToLower(installDir)):
		return "IPC_UNAUTHORIZED"
	case wantSigner == "" || i.Signer != wantSigner || !i.HashOK:
		return "IPC_UNAUTHORIZED"
	}
	return ""
}

// PipeSDDL builds the pipe DACL (nine-item #3): deny NETWORK and
// ANONYMOUS explicitly, allow SYSTEM and the one target user SID only.
// Everyone / Authenticated Users / Users-wide grants are rejected by
// ValidateSDDL (04 §2.2: ACL is only the first gate).
func PipeSDDL(userSID string) string {
	return PipeSDDLWithOptions(userSID, true)
}

// PipeSDDLWithOptions: denyNetwork=false exists only for dev/CI hosts
// whose client token carries the NETWORK group (SSH sessions and some
// CI runners use network logon; a real interactive UI token carries
// INTERACTIVE instead and is unaffected by the NU deny). The transport
// logs loudly when the deny is dropped; a production service install
// must never drop it.
func PipeSDDLWithOptions(userSID string, denyNetwork bool) string {
	deny := "(D;;GA;;;AN)"
	if denyNetwork {
		deny = "(D;;GA;;;NU)" + deny
	}
	return fmt.Sprintf("D:P%s(A;;GA;;;SY)(A;;GRGW;;;%s)", deny, userSID)
}

func ValidateSDDL(sddl, userSID string) error {
	return ValidateSDDLWithOptions(sddl, userSID, true)
}

func ValidateSDDLWithOptions(sddl, userSID string, denyNetwork bool) error {
	if !ValidSID(userSID) {
		return fmt.Errorf("invalid user SID %q", userSID)
	}
	for _, bad := range []string{";;;WD)", ";;;AU)", ";;;BU)"} {
		if strings.Contains(sddl, bad) {
			return fmt.Errorf("over-broad grant %s", bad)
		}
	}
	wants := []string{"(D;;GA;;;AN)", "(A;;GA;;;SY)", ";;;" + userSID + ")"}
	if denyNetwork {
		wants = append(wants, "(D;;GA;;;NU)")
	}
	for _, want := range wants {
		if !strings.Contains(sddl, want) {
			return fmt.Errorf("missing %s", want)
		}
	}
	return nil
}

// ValidSID accepts the canonical S-1-... textual form only, so an env
// override can never smuggle SDDL syntax into the DACL.
func ValidSID(s string) bool {
	if !strings.HasPrefix(s, "S-1-") || len(s) > 184 {
		return false
	}
	for _, c := range s[2:] {
		if !(c == '-' || (c >= '0' && c <= '9')) {
			return false
		}
	}
	return !strings.HasSuffix(s, "-") && !strings.Contains(s, "--")
}
