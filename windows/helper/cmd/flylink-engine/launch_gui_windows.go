//go:build windows

package main

import (
	"fmt"
	"os"
	"os/exec"
	"os/user"
	"path/filepath"
	"strings"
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
func launchGuiAsInteractiveUser(path string) (int, error) {
	if info, err := os.Stat(path); err != nil || info.IsDir() {
		return 0, fmt.Errorf("launch-gui: %s not found", path)
	}
	if pid, err := launchViaConsoleSessionToken(path); err == nil {
		return pid, nil
	} else {
		serviceLog("launch-gui: console-session launch failed: %v", err)
		if u, uerr := user.Current(); uerr == nil && isSystemSID(u.Uid) {
			return 0, err
		}
	}
	cmd := exec.Command(path)
	cmd.Dir = filepath.Dir(path)
	cmd.SysProcAttr = &syscall.SysProcAttr{
		CreationFlags: windows.CREATE_NEW_PROCESS_GROUP |
			windows.DETACHED_PROCESS,
	}
	if err := cmd.Start(); err != nil {
		return 0, fmt.Errorf("launch-gui: start: %w", err)
	}
	allowSetForegroundWindow(uint32(cmd.Process.Pid))
	serviceLog("launch-gui: started pid=%d as current user", cmd.Process.Pid)
	pid := cmd.Process.Pid
	if err := cmd.Process.Release(); err != nil {
		return 0, err
	}
	return pid, nil
}

func launchViaConsoleSessionToken(path string) (int, error) {
	session := windows.WTSGetActiveConsoleSessionId()
	if session == 0xFFFFFFFF {
		return 0, fmt.Errorf("no active console session")
	}
	var userToken windows.Token
	if err := windows.WTSQueryUserToken(session, &userToken); err != nil {
		return 0, fmt.Errorf("WTSQueryUserToken session=%d: %w", session, err)
	}
	defer userToken.Close()

	var primary windows.Token
	if err := windows.DuplicateTokenEx(
		userToken, windows.TOKEN_ALL_ACCESS, nil,
		windows.SecurityImpersonation, windows.TokenPrimary, &primary,
	); err != nil {
		return 0, fmt.Errorf("DuplicateTokenEx: %w", err)
	}
	defer primary.Close()

	var envBlock *uint16
	if err := windows.CreateEnvironmentBlock(&envBlock, primary, false); err != nil {
		return 0, fmt.Errorf("CreateEnvironmentBlock: %w", err)
	}
	defer windows.DestroyEnvironmentBlock(envBlock)

	appName, err := windows.UTF16PtrFromString(path)
	if err != nil {
		return 0, err
	}
	// Quoted command line: install path contains spaces
	// (C:\Program Files\FlyLink\FlyLink.exe).
	cmdLine, err := windows.UTF16PtrFromString(`"` + path + `"`)
	if err != nil {
		return 0, err
	}
	workDir, err := windows.UTF16PtrFromString(filepath.Dir(path))
	if err != nil {
		return 0, err
	}
	desktop, err := windows.UTF16PtrFromString(`winsta0\default`)
	if err != nil {
		return 0, err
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
		return 0, fmt.Errorf("CreateProcessAsUser: %w", err)
	}
	defer windows.CloseHandle(pi.Thread)
	defer windows.CloseHandle(pi.Process)
	// The installer foreground is ending; hand the new GUI the
	// right to come to the front instead of only flashing the
	// taskbar button. The app also raises itself once at startup.
	allowSetForegroundWindow(pi.ProcessId)
	serviceLog("launch-gui: started pid=%d session=%d as interactive user",
		pi.ProcessId, session)
	return int(pi.ProcessId), nil
}

func allowSetForegroundWindow(pid uint32) {
	_, _, _ = procAllowSetForegroundWindow.Call(uintptr(pid))
}

// processImagePath returns the full image path of pid.
func processImagePath(pid int) (string, bool) {
	h, err := windows.OpenProcess(
		windows.PROCESS_QUERY_LIMITED_INFORMATION, false,
		uint32(pid))
	if err != nil {
		return "", false
	}
	defer windows.CloseHandle(h)
	buf := make([]uint16, 1024)
	size := uint32(len(buf))
	if err := windows.QueryFullProcessImageName(h, 0,
		&buf[0], &size); err != nil {
		return "", false
	}
	return windows.UTF16ToString(buf[:size]), true
}

// guiProcessAliveAtPath reports whether pid is a live
// process running the installed GUI image in the active
// console session. Pid alone is not proof (pid reuse after
// the relaunched copy exits), and neither is the process
// name (any FlyLink.exe anywhere counted as success).
func guiProcessAliveAtPath(pid int, path string) bool {
	if pid <= 0 || path == "" {
		return false
	}
	h, err := windows.OpenProcess(
		windows.PROCESS_QUERY_LIMITED_INFORMATION, false,
		uint32(pid))
	if err != nil {
		return false
	}
	var code uint32
	err = windows.GetExitCodeProcess(h, &code)
	windows.CloseHandle(h)
	if err != nil || code != 259 { // STILL_ACTIVE
		return false
	}
	image, ok := processImagePath(pid)
	if !ok || !equalWindowsPath(image, path) {
		return false
	}
	return processInConsoleSession(pid)
}

func processInConsoleSession(pid int) bool {
	console := windows.WTSGetActiveConsoleSessionId()
	if console == 0xFFFFFFFF {
		return false
	}
	var session uint32
	if err := windows.ProcessIdToSessionId(uint32(pid),
		&session); err != nil {
		return false
	}
	return session == console
}

func equalWindowsPath(a, b string) bool {
	return strings.EqualFold(filepath.Clean(a), filepath.Clean(b))
}

// anyGuiProcessAliveAtPath reports whether the installed
// GUI image is running in the console session under any
// pid. The GUI is single-instance: a relaunched copy that
// signals the resident instance and exits is a successful
// relaunch even though its own pid is gone -- but the
// resident instance must be this install in this session,
// not any process that happens to share the name.
func anyGuiProcessAliveAtPath(path string) bool {
	if path == "" {
		return false
	}
	snap, err := windows.CreateToolhelp32Snapshot(
		windows.TH32CS_SNAPPROCESS, 0)
	if err != nil {
		return false
	}
	defer windows.CloseHandle(snap)
	var entry windows.ProcessEntry32
	entry.Size = uint32(unsafe.Sizeof(entry))
	if err := windows.Process32First(snap, &entry); err != nil {
		return false
	}
	for {
		name := windows.UTF16ToString(entry.ExeFile[:])
		if strings.EqualFold(name, "FlyLink.exe") &&
			guiProcessAliveAtPath(int(entry.ProcessID), path) {
			return true
		}
		if err := windows.Process32Next(snap, &entry); err != nil {
			return false
		}
	}
}
