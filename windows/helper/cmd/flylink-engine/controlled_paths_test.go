package main

import (
	"path/filepath"
	"runtime"
	"testing"
)

func TestControlledPathsDefaultsAndOverrides(t *testing.T) {
	dir := t.TempDir()
	cfg := config{installDir: dir}
	cp, err := resolveControlledPaths(cfg)
	if err != nil {
		t.Fatal(err)
	}
	wantMihomo := "mihomo"
	if runtime.GOOS == "windows" {
		wantMihomo = "mihomo.exe"
	}
	if cp.mihomo != filepath.Join(dir, wantMihomo) ||
		cp.wintunDLL != filepath.Join(dir, "wintun.dll") {
		t.Fatalf("defaults = %+v", cp)
	}
	// Override inside install dir with fixed basename: allowed.
	cfg.mihomoPath = filepath.Join(dir, "engine", "mihomo.exe")
	cfg.wintunDLL = filepath.Join(dir, "engine", "wintun.dll")
	if _, err := resolveControlledPaths(cfg); err != nil {
		t.Fatalf("in-dir override refused: %v", err)
	}
	// Arbitrary execution attempts: outside dir, wrong basename,
	// relative path — all refused.
	for name, bad := range map[string]config{
		"outside":  {installDir: dir, mihomoPath: filepath.Join(t.TempDir(), "mihomo.exe")},
		"basename": {installDir: dir, mihomoPath: filepath.Join(dir, "evil.exe")},
		"relative": {installDir: dir, mihomoPath: "mihomo.exe"},
		"dllName":  {installDir: dir, wintunDLL: filepath.Join(dir, "evil.dll")},
		"dllOut":   {installDir: dir, wintunDLL: filepath.Join(t.TempDir(), "wintun.dll")},
	} {
		if _, err := resolveControlledPaths(bad); err == nil {
			t.Fatalf("%s override accepted", name)
		}
	}
}
