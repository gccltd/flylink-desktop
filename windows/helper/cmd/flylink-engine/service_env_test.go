package main

import "testing"

func TestParseArgs(t *testing.T) {
	if action, err := parseArgs(nil); err != nil || action.verb != "" {
		t.Fatalf("no args: action=%+v err=%v", action, err)
	}
	for _, v := range []string{"install", "uninstall", "start", "stop", "status", "capture-user"} {
		if action, err := parseArgs([]string{"service", v}); err != nil || action.verb != v {
			t.Fatalf("service %s: action=%+v err=%v", v, action, err)
		}
	}
	// MSI grant-keys wiring: exactly one URL (or --clear) argument.
	action, err := parseArgs([]string{
		"service", "apply-grant-keys-url",
		"http://127.0.0.1:8787/api/desktop/grant-keys",
	})
	if err != nil || action.verb != "apply-grant-keys-url" ||
		action.arg != "http://127.0.0.1:8787/api/desktop/grant-keys" {
		t.Fatalf("apply-grant-keys-url: action=%+v err=%v", action, err)
	}
	if action, err := parseArgs([]string{
		"service", "apply-grant-keys-url", "--clear",
	}); err != nil || action.arg != "--clear" {
		t.Fatalf("apply-grant-keys-url --clear: action=%+v err=%v", action, err)
	}
	// MSI elevated SID capture: exactly one LogonUser account argument.
	if action, err := parseArgs([]string{
		"service", "capture-user-for", `DESKTOP-1\yi`,
	}); err != nil || action.verb != "capture-user-for" || action.arg != `DESKTOP-1\yi` {
		t.Fatalf("capture-user-for: action=%+v err=%v", action, err)
	}
	for _, bad := range [][]string{
		{"--config", "x"},
		{"service"},
		{"service", "restart"},
		{"service", "install", "extra"},
		{"install"},
		{"service", "apply-grant-keys-url"},
		{"service", "apply-grant-keys-url", ""},
		{"service", "capture-user-for"},
		{"service", "capture-user-for", ""},
		{"service", "capture-user-for", "yi", "extra"},
		{"service", "apply-grant-keys-url", "http://127.0.0.1:8787/api/desktop/grant-keys", "extra"},
	} {
		if _, err := parseArgs(bad); err == nil {
			t.Fatalf("args %v must be rejected", bad)
		}
	}
}

func TestMergeGrantKeysURLEnvironment(t *testing.T) {
	existing := []string{
		"FLYLINK_PIPE_USER_SID=S-1-5-21-1-2-3-1001",
		"FLYLINK_GRANT_KEYS_URL=https://portal.gccwebos.com/api/desktop/grant-keys",
		"",
	}
	got := mergeGrantKeysURLEnvironment(
		existing, "http://127.0.0.1:8787/api/desktop/grant-keys")
	want := []string{
		"FLYLINK_GRANT_KEYS_URL=http://127.0.0.1:8787/api/desktop/grant-keys",
		"FLYLINK_PIPE_USER_SID=S-1-5-21-1-2-3-1001",
	}
	if len(got) != len(want) {
		t.Fatalf("set: got %v want %v", got, want)
	}
	for i := range want {
		if got[i] != want[i] {
			t.Fatalf("set: got %v want %v", got, want)
		}
	}
	// --clear removes only the override, other entries survive.
	got = mergeGrantKeysURLEnvironment(got, "")
	if len(got) != 1 || got[0] != "FLYLINK_PIPE_USER_SID=S-1-5-21-1-2-3-1001" {
		t.Fatalf("clear: got %v", got)
	}
	// Fresh service (no Environment yet) gets exactly one entry.
	got = mergeGrantKeysURLEnvironment(
		nil, "https://iso.gccwebos.com/api/desktop/grant-keys")
	if len(got) != 1 ||
		got[0] != "FLYLINK_GRANT_KEYS_URL=https://iso.gccwebos.com/api/desktop/grant-keys" {
		t.Fatalf("fresh: got %v", got)
	}
}

func TestBuildServiceEnvironment(t *testing.T) {
	env := map[string]string{
		"FLYLINK_PIPE_NAME":                "flylink-engine-v1",
		"FLYLINK_REQUIRE_CLIENT_IDENTITY":  "1",
		"FLYLINK_PIPE_ALLOW_NETWORK_LOGON": "1", // must never persist
		"FLYLINK_INSTALL_DIR":              `C:\Program Files\FlyLink`,
		"UNRELATED":                        "nope",
	}
	cfg := config{userSID: "S-1-5-21-1-2-3-1001"}
	got := buildServiceEnvironment(cfg, func(k string) string { return env[k] })
	want := []string{
		"FLYLINK_PIPE_USER_SID=S-1-5-21-1-2-3-1001",
		`FLYLINK_INSTALL_DIR=C:\Program Files\FlyLink`,
		"FLYLINK_PIPE_NAME=flylink-engine-v1",
		"FLYLINK_REQUIRE_CLIENT_IDENTITY=1",
	}
	if len(got) != len(want) {
		t.Fatalf("got %v want %v", got, want)
	}
	for i := range want {
		if got[i] != want[i] {
			t.Fatalf("got %v want %v", got, want)
		}
	}
}
