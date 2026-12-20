//go:build windows

package main

import (
	"time"
	"unsafe"

	"golang.org/x/sys/windows"
)

var (
	modWtsapi32               = windows.NewLazySystemDLL("wtsapi32.dll")
	procWTSGetActiveConsoleId = modWtsapi32.NewProc("WTSGetActiveConsoleSessionId")
	procWTSQueryUserToken     = modWtsapi32.NewProc("WTSQueryUserToken")
)

// consoleUserSID resolves the interactive console user's SID. The MSI
// registers FlyLinkEngine as LocalSystem with no per-user environment,
// so at service start "current user" would be SYSTEM and the pipe DACL
// would lock the real user out. The console session user is the
// installing/using account on a single-user desktop. Returns "" when
// nobody is logged on to the console (boot before logon); the caller
// then keeps the SYSTEM SID and the pipe stays SYSTEM-only until the
// service restarts after logon — honest, never widened.
func consoleUserSID() string {
	// Bounded: WTS calls can stall in odd session states (CI runner);
	// service start must never hang on SID resolution.
	done := make(chan string, 1)
	go func() { done <- consoleUserSIDBlocking() }()
	select {
	case sid := <-done:
		return sid
	case <-time.After(3 * time.Second):
		return ""
	}
}

func consoleUserSIDBlocking() string {
	r1, _, _ := procWTSGetActiveConsoleId.Call()
	sessionID := uint32(r1)
	if sessionID == 0xFFFFFFFF {
		return ""
	}
	var token windows.Token
	r1, _, err := procWTSQueryUserToken.Call(
		uintptr(sessionID), uintptr(unsafe.Pointer(&token)))
	if r1 == 0 || token == 0 {
		_ = err
		return ""
	}
	defer token.Close()
	user, err := token.GetTokenUser()
	if err != nil || user == nil || user.User.Sid == nil {
		return ""
	}
	return user.User.Sid.String()
}
