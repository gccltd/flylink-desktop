//go:build linux

package main

// Linux equivalent semantics for Harness only: parent-death cleanup is
// stdin EOF (main loop) — the analogue of Job kill-on-close, not proof
// of Windows behaviour.
func jobDescription() string { return "linux-harness: stdin-EOF orphan cleanup (Job analogue)" }
