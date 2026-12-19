package main

import "testing"

func TestParseArgs(t *testing.T) {
	if verb, err := parseArgs(nil); err != nil || verb != "" {
		t.Fatalf("no args: verb=%q err=%v", verb, err)
	}
	for _, v := range []string{"install", "uninstall", "start", "stop", "status"} {
		if verb, err := parseArgs([]string{"service", v}); err != nil || verb != v {
			t.Fatalf("service %s: verb=%q err=%v", v, verb, err)
		}
	}
	for _, bad := range [][]string{
		{"--config", "x"},
		{"service"},
		{"service", "restart"},
		{"service", "install", "extra"},
		{"install"},
	} {
		if _, err := parseArgs(bad); err == nil {
			t.Fatalf("args %v must be rejected", bad)
		}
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
