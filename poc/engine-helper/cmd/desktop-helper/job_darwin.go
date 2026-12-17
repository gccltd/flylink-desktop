//go:build darwin

package main

// macOS: the engine runs inside the PacketTunnel Provider extension;
// orphan cleanup is owned by the system extension lifecycle, not a
// Job Object analogue. Harness only — real behaviour needs a Mac host.
func jobDescription() string {
	return "darwin-harness: Provider lifecycle owns cleanup (no Job Object)"
}
