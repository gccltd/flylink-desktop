package main

import (
	"path/filepath"
	"testing"
)

// Regression for the v0.2.10 lucky acceptance failure: with no
// FLYLINK_INSTALL_DIR the helper derives paths from its own
// directory (<install>\Engine), and the GUI path must climb
// one level to <install>\FlyLink.exe.
func TestDeriveGuiPath(t *testing.T) {
	root := filepath.Join(string(filepath.Separator), "Program Files", "FlyLink")
	engine := filepath.Join(root, "Engine")
	gui := filepath.Join(root, "FlyLink.exe")
	engineGui := filepath.Join(engine, "FlyLink.exe")
	existsIn := func(paths ...string) func(string) bool {
		set := map[string]bool{}
		for _, p := range paths {
			set[p] = true
		}
		return func(p string) bool { return set[p] }
	}
	cases := []struct {
		name   string
		dir    string
		exists func(string) bool
		want   string
	}{
		// Production: helper in Engine, GUI in parent.
		{"engineDirGuiInParent", engine, existsIn(gui), gui},
		// Same, but derivation raced the install (neither
		// file on disk yet): still the parent, never
		// Engine\FlyLink.exe.
		{"engineDirNothingExists", engine, existsIn(), gui},
		// FLYLINK_INSTALL_DIR set to the GUI root.
		{"guiRootDir", root, existsIn(gui), gui},
		// Dev layout: GUI side by side with the helper in
		// a directory that happens to be named Engine.
		{"engineDirGuiInside", engine, existsIn(engineGui, gui), engineGui},
		// Case-insensitive Engine match (Windows paths).
		{"engineDirLowercase", filepath.Join(root, "engine"),
			existsIn(gui), gui},
		// Arbitrary directory without a GUI: plain join, no
		// climb into an unrelated parent.
		{"otherDirNothingExists", filepath.Join(root, "Tools"),
			existsIn(), filepath.Join(root, "Tools", "FlyLink.exe")},
		{"emptyDir", "", existsIn(gui), ""},
	}
	for _, c := range cases {
		if got := deriveGuiPath(c.dir, c.exists); got != c.want {
			t.Errorf("%s: deriveGuiPath(%q) = %q, want %q",
				c.name, c.dir, got, c.want)
		}
	}
}

func TestCorrectGuiPath(t *testing.T) {
	root := filepath.Join(string(filepath.Separator), "Program Files", "FlyLink")
	engine := filepath.Join(root, "Engine")
	gui := filepath.Join(root, "FlyLink.exe")
	engineGui := filepath.Join(engine, "FlyLink.exe")
	existsIn := func(paths ...string) func(string) bool {
		set := map[string]bool{}
		for _, p := range paths {
			set[p] = true
		}
		return func(p string) bool { return set[p] }
	}
	cases := []struct {
		name   string
		path   string
		exists func(string) bool
		want   string
	}{
		// The exact v0.2.10 watchdog argument.
		{"buggyEnginePath", engineGui, existsIn(gui), gui},
		// Correct path that exists: untouched.
		{"correctPath", gui, existsIn(gui), gui},
		// GUI really inside Engine (dev layout): untouched.
		{"guiInsideEngine", engineGui, existsIn(engineGui), engineGui},
		// Neither exists: original path kept so the launch
		// failure names what the service asked for.
		{"nothingExists", engineGui, existsIn(), engineGui},
		// Non-Engine directory: never climb.
		{"otherDir", filepath.Join(root, "Tools", "FlyLink.exe"),
			existsIn(gui), filepath.Join(root, "Tools", "FlyLink.exe")},
		{"empty", "", existsIn(gui), ""},
	}
	for _, c := range cases {
		if got := correctGuiPath(c.path, c.exists); got != c.want {
			t.Errorf("%s: correctGuiPath(%q) = %q, want %q",
				c.name, c.path, got, c.want)
		}
	}
}
