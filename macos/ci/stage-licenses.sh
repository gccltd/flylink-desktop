#!/usr/bin/env bash
# Stage bundled licenses + SPDX SBOM into the macOS app resources.
#
# Compose Desktop copies app/resources/<os>-<arch>/ into the .app
# image (appResourcesRootDir in app/build.gradle.kts), the same
# mechanism the Windows MSI uses with windows-x64/. This script is
# the macOS counterpart of windows/ci/Stage-Engine.ps1 for the
# license payload only: the macOS test package bundles no engine
# binary (no Mihomo/Wintun, no PacketTunnel yet), so the SBOM
# inventories what actually ships (Lucide glyphs, Noto Sans SC
# font) while the GPL-3.0/Wintun texts and the shared notices file
# are carried for notice completeness. Internal test package only:
# unsigned, not notarized, not for external distribution.
set -euo pipefail

case "$(uname -m)" in
  arm64)  ARCH_DIR="macos-arm64" ;;
  x86_64) ARCH_DIR="macos-x64" ;;
  *) echo "unsupported macOS arch: $(uname -m)" >&2; exit 1 ;;
esac

DEST="app/resources/${ARCH_DIR}/licenses"
mkdir -p "$DEST"

LICENSE_FILES=(
  GPL-3.0.txt
  Wintun-LICENSE.txt
  LUCIDE-LICENSE.txt
  NOTO-SANS-SC-OFL.txt
  THIRD_PARTY_NOTICES.txt
)

for f in "${LICENSE_FILES[@]}"; do
  src="release/licenses/${f}"
  test -s "$src" || { echo "missing/empty license source: $src" >&2; exit 1; }
  cp "$src" "$DEST/$f"
  test -s "$DEST/$f" || { echo "staged license empty: $DEST/$f" >&2; exit 1; }
  cmp "$src" "$DEST/$f" || { echo "staged license differs from source: $f" >&2; exit 1; }
  echo "LICENSE-OK $f"
done

# SPDX 2.3 SBOM for the third-party payload that actually ships in
# the macOS package, generated and then re-parsed/validated here so
# a malformed SBOM fails staging, not the user.
python3 - "$DEST" <<'PY'
import hashlib, json, pathlib, sys, uuid
from datetime import datetime, timezone

dest = pathlib.Path(sys.argv[1])

def sha256(path):
    return hashlib.sha256(pathlib.Path(path).read_bytes()).hexdigest()

packages = [
    {
        "name": "lucide-icons",
        "SPDXID": "SPDXRef-Package-lucide-icons",
        "versionInfo": "NOASSERTION",
        "downloadLocation": "https://lucide.dev",
        "filesAnalyzed": False,
        "licenseConcluded": "ISC AND MIT",
        "checksums": [{
            "algorithm": "SHA256",
            "checksumValue": sha256("release/licenses/LUCIDE-LICENSE.txt"),
        }],
    },
    {
        "name": "noto-sans-sc",
        "SPDXID": "SPDXRef-Package-noto-sans-sc",
        "versionInfo": "NOASSERTION",
        "downloadLocation": "https://github.com/notofonts/noto-cjk",
        "filesAnalyzed": False,
        "licenseConcluded": "OFL-1.1",
        "checksums": [{
            "algorithm": "SHA256",
            "checksumValue": sha256(
                "app/src/desktopMain/resources/font/NotoSansSC-VF.ttf"),
        }],
    },
]

sbom = {
    "spdxVersion": "SPDX-2.3",
    "dataLicense": "CC0-1.0",
    "SPDXID": "SPDXRef-DOCUMENT",
    "name": "flylink-desktop-macos-sbom",
    "documentNamespace":
        "https://flinkvpn.com/spdx/flylink-desktop-macos-" + uuid.uuid4().hex,
    "creationInfo": {
        "created": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "creators": ["Tool: flylink macos/ci/stage-licenses.sh"],
    },
    "comment": (
        "macOS test package inventory: Lucide icons and Noto Sans SC "
        "ship in the app. GPL-3.0/Wintun license texts and "
        "THIRD_PARTY_NOTICES.txt are carried for notice completeness; "
        "the Windows Mihomo/Wintun binaries do not ship on macOS."
    ),
    "packages": packages,
    "hasExtractedLicensingInfos": [{
        "licenseId": "LicenseRef-Wintun-Prebuilt",
        "extractedText":
            "Wintun Prebuilt Binaries License; full text in Wintun-LICENSE.txt",
        "name": "Wintun Prebuilt Binaries License",
    }],
}

out = dest / "sbom.spdx.json"
out.write_text(json.dumps(sbom, indent=2) + "\n", encoding="utf-8")

# Validate what was just written: re-parse and check the contract.
doc = json.loads(out.read_text(encoding="utf-8"))
assert doc["spdxVersion"] == "SPDX-2.3", "sbom spdxVersion"
names = {p["name"] for p in doc["packages"]}
assert {"lucide-icons", "noto-sans-sc"} <= names, f"sbom packages: {names}"
for p in doc["packages"]:
    for c in p["checksums"]:
        v = c["checksumValue"]
        assert len(v) == 64 and all(ch in "0123456789abcdef" for ch in v), v
print("SBOM-OK sbom.spdx.json packages=" + ",".join(sorted(names)))
PY

test -s "$DEST/sbom.spdx.json"
echo "STAGE-MACOS-LICENSES-OK: licenses + sbom.spdx.json staged in $DEST"
