// Package winsec holds pure-logic models for POC-SEC-WIN-01 / POC-TUN-WIN-01:
// pipe DACL (SDDL) construction, Job limits, restricted-token plan, and
// desktop TUN config validation. Real DACL/token/Job enforcement is
// Windows-only (see cmd/desktop-helper job_windows.go, compile-verified).
package winsec

import (
	"fmt"
	"strings"
)

// PipeSDDL: SYSTEM + the one interactive user SID only; deny NETWORK and
// anonymous explicitly. Everyone/Authenticated-Users-wide grants rejected
// by ValidateSDDL (04 §2.2: ACL is only the first gate).
func PipeSDDL(userSID string) string {
	return fmt.Sprintf("D:P(D;;GA;;;NU)(D;;GA;;;AN)(A;;GA;;;SY)(A;;GRGW;;;%s)", userSID)
}

func ValidateSDDL(sddl, userSID string) error {
	for _, bad := range []string{";;;WD)", ";;;AU)", ";;;BU)"} { // Everyone/AuthUsers/Users
		if strings.Contains(sddl, bad) {
			return fmt.Errorf("over-broad grant %s", bad)
		}
	}
	for _, want := range []string{"(D;;GA;;;NU)", "(A;;GA;;;SY)", ";;;" + userSID + ")"} {
		if !strings.Contains(sddl, want) {
			return fmt.Errorf("missing %s", want)
		}
	}
	return nil
}

type JobLimits struct {
	KillOnJobClose   bool
	ActiveProcessMax int
	BreakawayAllowed bool
	MemoryMB, CPUPct int
	UIRestrictions   bool // no desktop/clipboard
}

func (j JobLimits) Validate() error {
	switch {
	case !j.KillOnJobClose:
		return fmt.Errorf("KILL_ON_JOB_CLOSE required (orphan prevention)")
	case j.ActiveProcessMax != 1:
		return fmt.Errorf("active process limit must be 1 (no child spawn)")
	case j.BreakawayAllowed:
		return fmt.Errorf("breakaway must be forbidden")
	case j.MemoryMB <= 0 || j.CPUPct <= 0 || j.CPUPct > 100:
		return fmt.Errorf("memory/CPU limits must be bounded")
	case !j.UIRestrictions:
		return fmt.Errorf("UI restrictions required")
	}
	return nil
}

type TokenPlan struct {
	Integrity        string
	PrivilegesKept   []string
	DenySIDs         []string
	CanCreateAdapter bool // must be false: Network Controller creates it
	CanModifyRoutes  bool
	CanReadUserFiles bool
	CanSpawnChild    bool
}

func (t TokenPlan) Validate() error {
	if t.Integrity != "Low" && t.Integrity != "Medium" {
		return fmt.Errorf("engine integrity must be Low/Medium, got %s", t.Integrity)
	}
	if len(t.PrivilegesKept) > 0 {
		return fmt.Errorf("restricted token keeps no privileges: %v", t.PrivilegesKept)
	}
	if t.CanCreateAdapter || t.CanModifyRoutes || t.CanReadUserFiles || t.CanSpawnChild {
		return fmt.Errorf("engine must not create adapter/modify routes/read user files/spawn")
	}
	return nil
}

// ValidateDesktopTunConfig rejects Android-isms and dangerous fields for
// the Windows helper config projection (05 §5.1, 03 §2.1.1 whitelist).
func ValidateDesktopTunConfig(cfg map[string]any) error {
	if fd, ok := cfg["file-descriptor"]; ok {
		if n, isNum := fd.(float64); !isNum || n != 0 {
			return fmt.Errorf("file-descriptor must be 0/absent on Windows (sing-tun rejects external fd)")
		}
	}
	for _, k := range []string{"external-controller", "external-ui", "secret", "allow-lan"} {
		if v, ok := cfg[k]; ok && v != "" && v != false {
			return fmt.Errorf("forbidden field %s (third unauthenticated channel)", k)
		}
	}
	tun, _ := cfg["tun"].(map[string]any)
	if tun == nil {
		return fmt.Errorf("tun section required")
	}
	if name, _ := tun["device"].(string); name == "" || strings.ContainsAny(name, `/\:*?"<>|`) {
		return fmt.Errorf("wintun adapter name invalid: %q", name)
	}
	if mtu, ok := tun["mtu"].(float64); ok && (mtu < 576 || mtu > 9000) {
		return fmt.Errorf("mtu out of range: %v", mtu)
	}
	if stack, _ := tun["stack"].(string); stack != "" && stack != "gvisor" && stack != "mixed" {
		return fmt.Errorf("stack must be gvisor/mixed, got %s", stack)
	}
	return nil
}
