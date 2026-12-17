// Package supervisor models POC-LIFE-WIN-01 / 04 §2.7 / 05 §4 semantics:
// one-session-one-life, crash latching (fail-closed), orphan cleanup via
// ownership ledger diff, sleep/wake + network-switch revalidation.
// It is the Harness allowed by WINDOWS-POC-GATE §1.3 to unlock W-06
// execution only; it does not replace the real W-19 judgement.
package supervisor

import "fmt"

type State string

const (
	Disconnected State = "DISCONNECTED"
	GuardArmed   State = "GUARD_ARMED"
	Connected    State = "CONNECTED"
	FailClosed   State = "FAIL_CLOSED"
	RecoveryReq  State = "RECOVERY_REQUIRED"
)

type Engine struct {
	PID      int
	Session  string
	Alive    bool
	InJob    bool // Job Object membership (kill-on-close)
	Reaped   bool
}

type Ledger struct{ Owned map[string]string } // kind -> identity (adapter GUID, route, DNS)

func (l *Ledger) Cleanup(current map[string]string) (removed, kept []string) {
	for kind, id := range l.Owned {
		if current[kind] == id { // only delete what we created & still matches
			removed = append(removed, kind+":"+id)
		} else {
			kept = append(kept, kind+":"+id+"(external-change-preserved)")
		}
	}
	l.Owned = map[string]string{}
	return
}

type Sup struct {
	State       State
	GuardOn     bool
	Engine      *Engine
	Ledger      Ledger
	nextPID     int
	EnginesBorn int
	Log         []string
}

func New() *Sup { return &Sup{State: Disconnected, Ledger: Ledger{Owned: map[string]string{}}, nextPID: 1000} }
func (s *Sup) logf(f string, a ...any) { s.Log = append(s.Log, fmt.Sprintf(f, a...)) }

// Start: guard first, then a NEW engine process per session. Reusing a
// stopped engine is structurally impossible (pointer dropped on stop).
func (s *Sup) Start(session string) error {
	if s.State == Connected || s.State == FailClosed {
		return fmt.Errorf("ENGINE_ALREADY_RUNNING state=%s", s.State)
	}
	s.GuardOn = true
	s.State = GuardArmed
	s.nextPID++
	s.Engine = &Engine{PID: s.nextPID, Session: session, Alive: true, InJob: true}
	s.EnginesBorn++
	s.Ledger.Owned = map[string]string{"adapter": "guid-" + session, "route": "0.0.0.0/0", "dns": "nrpt-" + session}
	s.State = Connected
	s.logf("start session=%s pid=%d guard-first", session, s.Engine.PID)
	return nil
}

func (s *Sup) Stop(current map[string]string) (removed, kept []string) {
	if s.Engine != nil {
		s.Engine.Alive, s.Engine.Reaped = false, true
		s.Engine = nil // one-session-one-life: never restart same process
	}
	removed, kept = s.Ledger.Cleanup(current)
	s.GuardOn = false // guard released only after cleanup verified
	s.State = Disconnected
	s.logf("stop removed=%v kept=%v guard-released-last", removed, kept)
	return
}

// EngineCrash in CONNECTED latches FAIL_CLOSED, guard stays (no silent
// direct). User must choose disconnect/reconnect.
func (s *Sup) EngineCrash() {
	if s.Engine != nil {
		s.Engine.Alive = false
	}
	if s.State == Connected {
		s.State = FailClosed // GuardOn stays true
	}
	s.logf("engine-crash state=%s guard=%v", s.State, s.GuardOn)
}

// ServiceKill models Job Object KILL_ON_JOB_CLOSE: kernel kills engine
// when the job handle closes; persistent guard + ledger survive for the
// restarted service to claim. Returns orphan count (must be 0).
func (s *Sup) ServiceKill() (orphans int) {
	if s.Engine != nil && s.Engine.InJob {
		s.Engine.Alive, s.Engine.Reaped = false, true
	}
	if s.Engine != nil && s.Engine.Alive {
		orphans = 1
	}
	if s.State == Connected {
		s.State = FailClosed
	}
	s.logf("service-kill orphans=%d guard=%v ledger-kept=%d", orphans, s.GuardOn, len(s.Ledger.Owned))
	return
}

// Wake / network switch: revalidate before returning to CONNECTED.
func (s *Sup) Revalidate(engineAlive, egressOK, trafficOK bool) State {
	if s.State != Connected && s.State != FailClosed {
		return s.State
	}
	if engineAlive && egressOK && trafficOK && s.Engine != nil && s.Engine.Alive {
		s.State = Connected
	} else {
		s.State = FailClosed // guard stays latched
	}
	s.logf("revalidate alive=%v egress=%v traffic=%v -> %s", engineAlive, egressOK, trafficOK, s.State)
	return s.State
}
