//go:build windows

package main

import (
	"fmt"
	"os"
	"os/exec"
	"os/user"
	"path/filepath"
	"syscall"
	"unsafe"

	"golang.org/x/sys/windows"
)

var (
	modUser32                    = windows.NewLazySystemDLL("user32.dll")
	procAllowSetForegroundWindow = modUser32.NewProc("AllowSetForegroundWindow")
)

// launchGuiAsInteractiveUser starts FlyLink.exe as the user on
// the active console session with their ordinary token.
//
// Primary path (MSI commit action, running as SYSTEM): query
// the console session's user token, duplicate it as a primary
// token, build that user's environment block and
// CreateProcessAsUser on winsta0\default. The new GUI is a
// normal unelevated process in the visible session, exactly as
// if the user had double-clicked the shortcut.
//
// Fallback (verb run by hand from a user shell, or no console
// session token available but we are not SYSTEM): plain detached
// exec as ourselves. As SYSTEM with no interactive user there
// is nobody to show the window to, so that case errors and the
// MSI (Return="ignore") still completes the install.
func launchGuiAsInteractiveUser(path string) error {
	if info, err := os.Stat(path); err != nil || info.IsDir() {
		return fmt.Errorf("launch-gui: %s not found", path)
	}
	if err := launchViaConsoleSessionToken(path); err == nil {
		return nil
	} else {
		serviceLog("launch-gui: console-session launch failed: %v", err)
		if u, uerr := user.Current(); uerr == nil && isSystemSID(u.Uid) {
			return err
		}
	}
	cmd := exec.Command(path)
	cmd.Dir = filepath.Dir(path)
	cmd.SysProcAttr = &syscall.SysProcAttr{
		CreationFlags: windows.CREATE_NEW_PROCESS_GROUP |
			windows.DETACHED_PROCESS,
	}
	if err := cmd.Start(); err != nil {
		return fmt.Errorf("launch-gui: start: %w", err)
	}
	allowSetForegroundWindow(uint32(cmd.Process.Pid))
	serviceLog("launch-gui: started pid=%d as current user", cmd.Process.Pid)
	return cmd.Process.Release()
}

func launchViaConsoleSessionToken(path string) error {
	session := windows.WTSGetActiveConsoleSessionId()
	if session == 0xFFFFFFFF {
		return fmt.Errorf("no active console session")
	}
	var userToken windows.Token
	if err := windows.WTSQueryUserToken(session, &userToken); err != nil {
		return fmt.Errorf("WTSQueryUserToken session=%d: %w", session, err)
	}
	defer userToken.Close()

	var primary windows.Token
	if err := windows.DuplicateTokenEx(
		userToken, windows.TOKEN_ALL_ACCESS, nil,
		windows.SecurityImpersonation, windows.TokenPrimary, &primary,
	); err != nil {
		return fmt.Errorf("DuplicateTokenEx: %w", err)
	}
	defer primary.Close()

	var envBlock *uint16
	if err := windows.CreateEnvironmentBlock(&envBlock, primary, false); err != nil {
		return fmt.Errorf("CreateEnvironmentBlock: %w", err)
	}
	defer windows.DestroyEnvironmentBlock(envBlock)

	appName, err := windows.UTF16PtrFromString(path)
	if err != nil {
		return err
	}
	// Quoted command line: install path contains spaces
	// (C:\Program Files\FlyLink\FlyLink.exe).
	cmdLine, err := windows.UTF16PtrFromString(`"` + path + `"`)
	if err != nil {
		return err
	}
	workDir, err := windows.UTF16PtrFromString(filepath.Dir(path))
	if err != nil {
		return err
	}
	desktop, err := windows.UTF16PtrFromString(`winsta0\default`)
	if err != nil {
		return err
	}
	si := &windows.StartupInfo{
		Cb:         uint32(unsafe.Sizeof(windows.StartupInfo{})),
		Desktop:    desktop,
		Flags:      windows.STARTF_USESHOWWINDOW,
		ShowWindow: windows.SW_SHOWNORMAL,
	}
	pi := &windows.ProcessInformation{}
	if err := windows.CreateProcessAsUser(
		primary, appName, cmdLine, nil, nil, false,
		windows.CREATE_UNICODE_ENVIRONMENT|
			windows.CREATE_NEW_PROCESS_GROUP,
		envBlock, workDir, si, pi,
	); err != nil {
		return fmt.Errorf("CreateProcessAsUser: %w", err)
	}
	defer windows.CloseHandle(pi.Thread)
	defer windows.CloseHandle(pi.Process)
	// The installer foreground is ending; hand the new GUI the
	// right to come to the front instead of only flashing the
	// taskbar button. The app also raises itself once at startup.
	allowSetForegroundWindow(pi.ProcessId)
	serviceLog("launch-gui: started pid=%d session=%d as interactive user",
		pi.ProcessId, session)
	return nil
}

func allowSetForegroundWindow(pid uint32) {
	_, _, _ = procAllowSetForegroundWindow.Call(uintptr(pid))
}
