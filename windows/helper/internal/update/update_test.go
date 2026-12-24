package update

import "testing"

func TestVersion(t *testing.T) {
	if !ValidVersion("0.2.1") || ValidVersion("v0.2.1") || ValidVersion("../x") {
		t.Fatal("version validation")
	}
	if !Newer("0.2.1", "0.2.0") || Newer("0.2.0", "0.2.0") || Newer("0.1.9", "0.2.0") {
		t.Fatal("newer compare")
	}
	s := New(Deps{CurrentVersion: "0.2.0", Dir: t.TempDir()})
	if _, err := s.Start("0.2.0"); err == nil {
		t.Fatal("same version must refuse")
	}
	if _, err := s.Start("bad"); err == nil {
		t.Fatal("bad version must refuse")
	}
}
