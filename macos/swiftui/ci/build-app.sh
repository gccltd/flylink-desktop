#!/usr/bin/env bash
# Build universal (arm64 + x86_64) FlinkVPN.app + zip + dmg, ad-hoc signed.
# No Developer ID / notarization yet: Gatekeeper will warn on first open.
set -euo pipefail
cd "$(dirname "$0")/.."
VERSION="${VERSION:-0.2.2}"
OUT="dist"
rm -rf "$OUT" .build
swift build -c release --arch arm64 --arch x86_64
BIN=".build/apple/Products/Release/FlinkVPNMac"
lipo -info "$BIN"
lipo -info "$BIN" | grep -q "arm64" && lipo -info "$BIN" | grep -q "x86_64"
APP="$OUT/FlinkVPN.app"
mkdir -p "$APP/Contents/MacOS" "$APP/Contents/Resources"
cp "$BIN" "$APP/Contents/MacOS/FlinkVPN"
cat > "$APP/Contents/Info.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
<key>CFBundleName</key><string>FlinkVPN</string>
<key>CFBundleDisplayName</key><string>FlinkVPN</string>
<key>CFBundleIdentifier</key><string>com.flinkvpn.desktop</string>
<key>CFBundleVersion</key><string>$VERSION</string>
<key>CFBundleShortVersionString</key><string>$VERSION</string>
<key>CFBundleExecutable</key><string>FlinkVPN</string>
<key>CFBundlePackageType</key><string>APPL</string>
<key>LSMinimumSystemVersion</key><string>13.0</string>
<key>NSHighResolutionCapable</key><true/>
</dict></plist>
PLIST
codesign --force --deep --sign - "$APP"
codesign --verify --deep --strict "$APP"
mkdir -p "$OUT/shots"
"$APP/Contents/MacOS/FlinkVPN" --render-shots "$OUT/shots" || true
ls -la "$OUT/shots"
ditto -c -k --keepParent "$APP" "$OUT/FlinkVPN-mac-$VERSION.zip"
hdiutil create -volname FlinkVPN -srcfolder "$APP" -ov -format UDZO "$OUT/FlinkVPN-mac-$VERSION.dmg"
shasum -a 256 "$OUT/FlinkVPN-mac-$VERSION.zip" "$OUT/FlinkVPN-mac-$VERSION.dmg"
ls -la "$OUT"
