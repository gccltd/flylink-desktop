//go:build windows && !amd64

package nettx

import "context"

// The WFP struct layouts in wfp_windows.go are verified for 64-bit
// Windows only. On other architectures the kill switch fails closed
// (Apply rolls back) instead of risking a corrupt FWPM_FILTER0.
func (WindowsBackend) EnableKillSwitch(_ context.Context, ks KillSwitch) error {
	build := BuildDNSGuardRules
	if ks.Enabled {
		build = BuildKillSwitchRules
	}
	if _, err := build(ks); err != nil {
		return err
	}
	return ErrKillSwitchUnsupported
}

// DisableKillSwitch is a no-op success: nothing was ever enabled.
func (WindowsBackend) DisableKillSwitch(_ context.Context) error { return nil }

// KillSwitchActive always reports false here.
func KillSwitchActive() bool { return false }

// KillSwitchResidue always reports no residue here: this build can
// never have created WFP objects.
func KillSwitchResidue() (bool, error) { return false, nil }
