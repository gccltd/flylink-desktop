package update

import (
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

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

// Website-first resolution with GitHub fallback (v0.2.7): the
// manifest sha256 feeds the same digest check as the GitHub
// digest; a bad/unreachable manifest falls back, never installs
// unverified.
func TestDownloadWebsiteFirstGitHubFallback(t *testing.T) {
	msi := []byte("fake-msi-bytes")
	sum := sha256.Sum256(msi)
	digest := hex.EncodeToString(sum[:])

	assetSrv := httptest.NewServer(http.HandlerFunc(
		func(w http.ResponseWriter, r *http.Request) {
			_, _ = w.Write(msi)
		}))
	defer assetSrv.Close()

	manifest := func(version, sha string) *httptest.Server {
		return httptest.NewServer(http.HandlerFunc(
			func(w http.ResponseWriter, r *http.Request) {
				fmt.Fprintf(w, `{"schemaVersion":1,`+
					`"product":"flinkvpn-desktop","version":%q,`+
					`"tag":"v%s","assets":{"windows":{`+
					`"name":"FlinkVPN-%s.msi","url":%q,`+
					`"sha256":%q,"size":%d}}}`,
					version, version, version,
					assetSrv.URL+"/FlinkVPN-"+version+".msi",
					sha, len(msi))
			}))
	}
	github := func(version string) *httptest.Server {
		return httptest.NewServer(http.HandlerFunc(
			func(w http.ResponseWriter, r *http.Request) {
				fmt.Fprintf(w, `{"tag_name":"v%s","assets":[{`+
					`"name":"FlinkVPN-%s.msi",`+
					`"browser_download_url":%q,`+
					`"digest":"sha256:%s","size":%d}]}`,
					version, version,
					assetSrv.URL+"/FlinkVPN-"+version+".msi",
					digest, len(msi))
			}))
	}
	down := httptest.NewServer(http.HandlerFunc(
		func(w http.ResponseWriter, r *http.Request) {
			http.Error(w, "nope", http.StatusServiceUnavailable)
		}))
	defer down.Close()

	newSvc := func(web, gh string) *Service {
		return New(Deps{CurrentVersion: "0.2.6", Dir: t.TempDir(),
			WebsiteManifestURL: web, ReleaseAPIURL: gh})
	}

	// Website manifest alone resolves and verifies.
	web := manifest("0.2.7", digest)
	defer web.Close()
	path, err := newSvc(web.URL, down.URL).download("0.2.7")
	if err != nil || !strings.HasSuffix(path, "FlinkVPN-0.2.7.msi") {
		t.Fatalf("website path: %v %q", err, path)
	}

	// Website down -> GitHub fallback resolves and verifies.
	gh := github("0.2.7")
	defer gh.Close()
	if _, err := newSvc(down.URL, gh.URL).download("0.2.7"); err != nil {
		t.Fatalf("github fallback: %v", err)
	}

	// Website manifest for another version -> GitHub fallback,
	// never the mismatched manifest asset.
	stale := manifest("0.2.6", digest)
	defer stale.Close()
	if _, err := newSvc(stale.URL, gh.URL).download("0.2.7"); err != nil {
		t.Fatalf("stale manifest fallback: %v", err)
	}

	// Both sources down -> error, nothing downloaded.
	if _, err := newSvc(down.URL, down.URL).download("0.2.7"); err == nil {
		t.Fatal("both down must fail")
	}

	// Manifest digest mismatch -> GitHub fallback still carries
	// the update (both sources pass the same digest check).
	bad := manifest("0.2.7", strings.Repeat("0", 64))
	defer bad.Close()
	if _, err := newSvc(bad.URL, gh.URL).download("0.2.7"); err != nil {
		t.Fatalf("digest mismatch fallback: %v", err)
	}

	// Digest mismatch with GitHub down -> rejected and removed.
	svc := newSvc(bad.URL, down.URL)
	if _, err := svc.download("0.2.7"); err == nil ||
		!strings.Contains(err.Error(), "DIGEST_MISMATCH") {
		t.Fatalf("digest mismatch: %v", err)
	}
	if _, err := os.Stat(filepath.Join(svc.deps.Dir,
		"FlinkVPN-0.2.7.msi")); !os.IsNotExist(err) {
		t.Fatal("mismatched download must be removed")
	}
}
