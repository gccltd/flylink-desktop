package main

import (
	"os"
	"path/filepath"
	"strings"
)

// GUI relaunch path derivation (v0.2.10 lucky acceptance bug):
// the shipped layout is
//
//	<install>\FlyLink.exe          (GUI)
//	<install>\Engine\flylink-engine.exe
//	<install>\Engine\mihomo.exe
//	<install>\Engine\wintun.dll
//
// controlledPaths.installDir is the directory mihomo/wintun are
// derived from: FLYLINK_INSTALL_DIR when set, else the helper
// executable's own directory. Production MSI installs do not
// set FLYLINK_INSTALL_DIR, so installDir is <install>\Engine
// and joining it with FlyLink.exe produced the nonexistent
// <install>\Engine\FlyLink.exe -- the update watchdog then
// failed to relaunch the GUI after every silent update.
//
// deriveGuiPath resolves the GUI from that same directory
// without assuming which of the two meanings installDir has:
// an existing FlyLink.exe in the directory wins (GUI-root
// FLYLINK_INSTALL_DIR, or a dev layout with everything side by
// side); otherwise, when the directory is the shipped Engine
// subdirectory, the GUI is its parent. When neither file
// exists yet (derivation raced an install), the shipped layout
// is assumed for an Engine directory so the watchdog still
// targets the path the MSI is about to lay down, and the
// plain join otherwise. The climb is deliberately limited to
// a directory literally named Engine: an arbitrary installDir
// must never cause the service to launch a FlyLink.exe from
// some unrelated parent.
func deriveGuiPath(dir string, exists func(string) bool) string {
	if strings.TrimSpace(dir) == "" {
		return ""
	}
	if exists == nil {
		exists = fileExists
	}
	here := filepath.Join(dir, "FlyLink.exe")
	if exists(here) {
		return here
	}
	if strings.EqualFold(filepath.Base(dir), "Engine") {
		parent := filepath.Join(filepath.Dir(dir), "FlyLink.exe")
		if exists(parent) {
			return parent
		}
		// Neither exists: shipped layout puts the GUI in
		// the parent of Engine, never inside it.
		return parent
	}
	return here
}

// correctGuiPath repairs a GUI path handed to the update
// watchdog by an older service build that derived
// <install>\Engine\FlyLink.exe: if the given path does not
// exist but its Engine parent's sibling FlyLink.exe does,
// launch that instead. A path that exists, or whose corrected
// form does not exist either, is returned unchanged so launch
// failures stay honest and attributable to the original path.
func correctGuiPath(path string, exists func(string) bool) string {
	if strings.TrimSpace(path) == "" {
		return path
	}
	if exists == nil {
		exists = fileExists
	}
	if exists(path) {
		return path
	}
	dir := filepath.Dir(path)
	if !strings.EqualFold(filepath.Base(dir), "Engine") {
		return path
	}
	parent := filepath.Join(filepath.Dir(dir), "FlyLink.exe")
	if exists(parent) {
		return parent
	}
	return path
}

func fileExists(path string) bool {
	st, err := os.Stat(path)
	return err == nil && !st.IsDir()
}
