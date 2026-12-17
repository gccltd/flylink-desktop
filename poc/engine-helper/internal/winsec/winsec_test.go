package winsec

import "testing"

func TestSecAndTunModels(t *testing.T) {
	sddl := PipeSDDL("S-1-5-21-1001")
	if err := ValidateSDDL(sddl, "S-1-5-21-1001"); err != nil {
		t.Fatal(err)
	}
	if err := ValidateSDDL("D:(A;;GA;;;WD)(A;;GA;;;SY)", "S-1-5-21-1001"); err == nil {
		t.Fatal("Everyone grant must reject")
	}
	good := JobLimits{KillOnJobClose: true, ActiveProcessMax: 1, MemoryMB: 512, CPUPct: 50, UIRestrictions: true}
	if err := good.Validate(); err != nil {
		t.Fatal(err)
	}
	bad := good
	bad.KillOnJobClose = false
	if err := bad.Validate(); err == nil {
		t.Fatal("job without kill-on-close must reject")
	}
	if err := (TokenPlan{Integrity: "Low"}).Validate(); err != nil {
		t.Fatal(err)
	}
	if err := (TokenPlan{Integrity: "System"}).Validate(); err == nil {
		t.Fatal("SYSTEM engine plan must reject (risk-acceptance gate)")
	}
	if err := (TokenPlan{Integrity: "Low", CanModifyRoutes: true}).Validate(); err == nil {
		t.Fatal("route-modifying engine must reject")
	}
	okCfg := map[string]any{"tun": map[string]any{"device": "FlyLink", "mtu": 1280.0, "stack": "gvisor"}}
	if err := ValidateDesktopTunConfig(okCfg); err != nil {
		t.Fatal(err)
	}
	for name, cfg := range map[string]map[string]any{
		"fd":      {"file-descriptor": 7.0, "tun": map[string]any{"device": "FlyLink"}},
		"extctl":  {"external-controller": "127.0.0.1:9090", "tun": map[string]any{"device": "FlyLink"}},
		"badname": {"tun": map[string]any{"device": `..\evil`}},
		"badmtu":  {"tun": map[string]any{"device": "FlyLink", "mtu": 100.0}},
	} {
		if err := ValidateDesktopTunConfig(cfg); err == nil {
			t.Fatalf("%s must reject", name)
		}
	}
}
