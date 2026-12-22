package main

import "testing"

func TestIsSystemSID(t *testing.T) {
	for _, sid := range []string{"S-1-5-18", "S-1-5-19", "S-1-5-20"} {
		if !isSystemSID(sid) {
			t.Fatalf("%s must be a system SID", sid)
		}
	}
	for _, sid := range []string{"S-1-5-21-1-2-3-1001", "S-1-5-32-544", ""} {
		if isSystemSID(sid) {
			t.Fatalf("%q must not be a system SID", sid)
		}
	}
}

func TestCaptureInstallUserForEmptyAccountKeepsExisting(t *testing.T) {
	// Empty LogonUser (SYSTEM-context deployment) must be a no-op,
	// never an error that could fail the install.
	if err := captureInstallUserFor(""); err != nil {
		t.Fatalf("empty account: %v", err)
	}
	if err := captureInstallUserFor("   "); err != nil {
		t.Fatalf("blank account: %v", err)
	}
}
