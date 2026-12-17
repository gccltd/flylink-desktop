//go:build windows

package main

import (
	"fmt"
	"syscall"
	"unsafe"
)

// Real Win32 Job Object wiring (compile-verified on Linux via cross-build;
// NOT executed — no Windows host in this round). Constants per Win32 API:
// JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE=0x2000, ACTIVE_PROCESS=0x8,
// JOB_OBJECT_UILIMIT_* desktop/clipboard restrictions.
const (
	jobLimitKillOnClose   = 0x00002000
	jobLimitActiveProcess = 0x00000008
	jobObjectBasicLimit   = 2 // JobObjectBasicLimitInformation
	jobObjectUILimit      = 4 // JobObjectBasicUIRestrictions
	uiLimitDesktop        = 0x00000040
	uiLimitClipboard      = 0x00000002
	uiLimitHandles        = 0x00000001
)

type basicLimitInfo struct {
	PerProcessUserTime, PerJobUserTime int64
	LimitFlags                         uint32
	MinWorkingSet, MaxWorkingSet       uintptr
	ActiveProcessLimit                 uint32
	Affinity                           uintptr
	PriorityClass, SchedulingClass     uint32
}

var (
	kernel32               = syscall.NewLazyDLL("kernel32.dll")
	procCreateJobObjectW   = kernel32.NewProc("CreateJobObjectW")
	procSetInformationJob  = kernel32.NewProc("SetInformationJobObject")
	procAssignProcessToJob = kernel32.NewProc("AssignProcessToJobObject")
	procGetCurrentProcess  = kernel32.NewProc("GetCurrentProcess")
)

// assignSelfToJob is called by the Service-side launcher pattern in the
// real build (suspended create -> assign -> resume, 04 §2.5). Kept as a
// callable unit so the cross-compile proves the syscall surface.
func assignSelfToJob() error {
	job, _, err := procCreateJobObjectW.Call(0, 0)
	if job == 0 {
		return fmt.Errorf("CreateJobObjectW: %w", err)
	}
	info := basicLimitInfo{LimitFlags: jobLimitKillOnClose | jobLimitActiveProcess, ActiveProcessLimit: 1}
	if r, _, e := procSetInformationJob.Call(job, jobObjectBasicLimit,
		uintptr(unsafe.Pointer(&info)), unsafe.Sizeof(info)); r == 0 {
		return fmt.Errorf("SetInformationJobObject(basic): %w", e)
	}
	ui := uint32(uiLimitDesktop | uiLimitClipboard | uiLimitHandles)
	if r, _, e := procSetInformationJob.Call(job, jobObjectUILimit,
		uintptr(unsafe.Pointer(&ui)), unsafe.Sizeof(ui)); r == 0 {
		return fmt.Errorf("SetInformationJobObject(ui): %w", e)
	}
	self, _, _ := procGetCurrentProcess.Call()
	if r, _, e := procAssignProcessToJob.Call(job, self); r == 0 {
		return fmt.Errorf("AssignProcessToJobObject: %w", e)
	}
	return nil // job handle intentionally held for process lifetime
}

func jobDescription() string {
	return "windows: Job Object KILL_ON_JOB_CLOSE|ACTIVE_PROCESS=1|UI-restrictions (compile-verified only)"
}

var _ = assignSelfToJob
