package supervisor

import "testing"

func cur(s *Sup) map[string]string {
	m := map[string]string{}
	for k, v := range s.Ledger.Owned {
		m[k] = v
	}
	return m
}

func TestLifecycleScenarios(t *testing.T) {
	s := New()
	// repeat start/stop truth + one-session-one-life (new PID each time)
	pids := map[int]bool{}
	for _, sess := range []string{"a", "b", "c"} {
		if err := s.Start(sess); err != nil {
			t.Fatal(err)
		}
		if pids[s.Engine.PID] {
			t.Fatal("engine process reused across sessions")
		}
		pids[s.Engine.PID] = true
		if err := s.Start("dup"); err == nil {
			t.Fatal("double start must fail")
		}
		s.Stop(cur(s))
		if s.State != Disconnected || s.GuardOn || s.Engine != nil {
			t.Fatal("stop must fully clean")
		}
	}
	// engine crash -> FAIL_CLOSED, guard latched; second real connect after stop
	s.Start("d")
	s.EngineCrash()
	if s.State != FailClosed || !s.GuardOn {
		t.Fatal("crash must latch fail-closed with guard")
	}
	s.Stop(cur(s))
	if err := s.Start("e"); err != nil || s.State != Connected {
		t.Fatal("second connect after abnormal stop")
	}
	// service kill -> Job reaps engine, zero orphans, guard+ledger survive
	if orphans := s.ServiceKill(); orphans != 0 {
		t.Fatal("orphan engine after service kill")
	}
	if !s.GuardOn || len(s.Ledger.Owned) == 0 {
		t.Fatal("guard/ledger must survive service death")
	}
	s.Stop(cur(s))
	// sleep/wake + network switch revalidation
	s.Start("f")
	if s.Revalidate(true, true, true) != Connected {
		t.Fatal("wake revalidate ok")
	}
	if s.Revalidate(true, false, false) != FailClosed || !s.GuardOn {
		t.Fatal("network switch failure must latch")
	}
	// external change preserved by ledger diff cleanup
	c := cur(s)
	c["dns"] = "user-changed"
	removed, kept := s.Stop(c)
	if len(kept) != 1 || len(removed) != 2 {
		t.Fatalf("diff cleanup removed=%v kept=%v", removed, kept)
	}
}
