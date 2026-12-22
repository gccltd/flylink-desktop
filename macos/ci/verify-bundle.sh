#!/usr/bin/env bash
# Verify a built FlyLink.app (app image or the copy inside the DMG):
# executable + bundle id present, and the licenses/ payload complete
# and byte-identical to release/licenses/, SBOM parseable with the
# expected packages. Usage: verify-bundle.sh <path-to-FlyLink.app>
set -euo pipefail

APP="${1:?usage: verify-bundle.sh <FlyLink.app>}"
test -d "$APP" || { echo "app bundle not found: $APP" >&2; exit 1; }

EXE="$APP/Contents/MacOS/FlyLink"
test -x "$EXE" || { echo "app executable missing/not executable: $EXE" >&2; exit 1; }
echo "BUNDLE-OK executable $EXE"

PLIST="$APP/Contents/Info.plist"
test -s "$PLIST" || { echo "Info.plist missing: $PLIST" >&2; exit 1; }
if command -v plutil >/dev/null 2>&1; then
  BUNDLE_ID="$(plutil -extract CFBundleIdentifier raw "$PLIST")"
else
  BUNDLE_ID="$(grep -A1 CFBundleIdentifier "$PLIST" | tail -1 | sed 's/<[^>]*>//g' | tr -d '[:space:]')"
fi
echo "BUNDLE-OK CFBundleIdentifier=$BUNDLE_ID"
test "$BUNDLE_ID" = "com.flinkvpn.desktop" || {
  echo "unexpected bundle id: $BUNDLE_ID" >&2; exit 1; }

# jpackage app-resources land somewhere under Contents/; locate the
# licenses dir by its SBOM instead of hard-coding the layout.
SBOM="$(find "$APP/Contents" -type f -name sbom.spdx.json | head -1)"
test -n "$SBOM" || { echo "sbom.spdx.json not found inside $APP" >&2; exit 1; }
LICENSES_DIR="$(dirname "$SBOM")"
echo "BUNDLE-OK licenses dir: $LICENSES_DIR"

for f in GPL-3.0.txt Wintun-LICENSE.txt LUCIDE-LICENSE.txt \
         NOTO-SANS-SC-OFL.txt THIRD_PARTY_NOTICES.txt; do
  test -s "$LICENSES_DIR/$f" || {
    echo "license missing in bundle: $f" >&2; exit 1; }
  cmp "release/licenses/$f" "$LICENSES_DIR/$f" || {
    echo "bundled license differs from release/licenses/$f" >&2; exit 1; }
  echo "LICENSE-OK $f (byte-identical to release/licenses/)"
done

python3 - "$SBOM" <<'PY'
import json, pathlib, sys
doc = json.loads(pathlib.Path(sys.argv[1]).read_text(encoding="utf-8"))
assert doc["spdxVersion"] == "SPDX-2.3", "sbom spdxVersion"
names = {p["name"] for p in doc["packages"]}
assert {"lucide-icons", "noto-sans-sc"} <= names, f"sbom packages: {names}"
for p in doc["packages"]:
    assert p["licenseConcluded"], p["name"]
    for c in p["checksums"]:
        v = c["checksumValue"]
        assert len(v) == 64 and all(ch in "0123456789abcdef" for ch in v), v
print("SBOM-OK bundled sbom.spdx.json packages=" + ",".join(sorted(names)))
PY

echo "VERIFY-MACOS-BUNDLE-OK: $APP"
