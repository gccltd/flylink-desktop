//go:build windows && !amd64

package nettx

import "context"

// The WFP struct layouts in wfp_windows.go are verified for 64-bit
// Windows only. On other architectures (e.g. Windows arm64) any
// armed WFP plan — kill switch or DNS guard — fails closed here
// (Apply rolls back, the connection is refused) instead of risking
// a corrupt FWPM_FILTER0. The explicit escape hatch is the ops
// gate: with FLYLINK_ALLOW_KILL_SWITCH=0 the plan arms no WFP at
// all, EnableKillSwitch is never called, and the connection
// proceeds with DNS leak protection explicitly off (logged and
// reported in status by the engine), as it did before the guard
// existed. There is no silent middle state.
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
