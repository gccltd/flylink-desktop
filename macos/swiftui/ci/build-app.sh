#!/usr/bin/env bash
# Build universal (arm64 + x86_64) FlinkVPN.app + zip + dmg, ad-hoc signed.
# No Developer ID / notarization yet: Gatekeeper will warn on first open.
set -euo pipefail
cd "$(dirname "$0")/.."
VERSION="${VERSION:-0.2.11}"
OUT="dist"
rm -rf "$OUT" .build
swift build -c release --arch arm64 --arch x86_64
BIN=".build/apple/Products/Release/FlinkVPNMac"
lipo -info "$BIN"
lipo -info "$BIN" | grep -q "arm64" && lipo -info "$BIN" | grep -q "x86_64"
APP="$OUT/FlinkVPN.app"
mkdir -p "$APP/Contents/MacOS" "$APP/Contents/Resources"
cp "$BIN" "$APP/Contents/MacOS/FlinkVPN"
cp Resources/logo.png "$APP/Contents/Resources/logo.png"
# Menu-bar F: tight-cropped from logo.png at true proportions
# (ci/make-menubar-icon.py); code aspect-fits it, never stretches.
# Monochrome template: system renders it black/white per menu bar.
cp Resources/MenuBarIconTemplate.png "$APP/Contents/Resources/MenuBarIconTemplate.png"
cp Resources/shield.png "$APP/Contents/Resources/shield.png"
# App icon: Resources/AppIcon.png (1024, macOS grid: rounded-rect
# inset + F at 52% -- full-bleed logo read oversized in the Dock)
cp Resources/AppIcon.png "$APP/Contents/Resources/AppIcon.png"
ICONSET="$OUT/AppIcon.iconset"; mkdir -p "$ICONSET"
for sz in 16 32 64 128 256 512; do sips -z $sz $sz Resources/AppIcon.png --out "$ICONSET/icon_${sz}x${sz}.png" >/dev/null; done
for sz in 16 32 64 128 256; do d=$((sz*2)); sips -z $d $d Resources/AppIcon.png --out "$ICONSET/icon_${sz}x${sz}@2x.png" >/dev/null; done
iconutil -c icns "$ICONSET" -o "$APP/Contents/Resources/AppIcon.icns"
# Bundled Mihomo engine (darwin, same pinned version as Windows v1.19.35)
MIHOMO_VERSION="v1.19.35"
for arch in amd64 arm64; do
  curl -fsSL -o "$OUT/mihomo-$arch.gz" "https://github.com/MetaCubeX/mihomo/releases/download/$MIHOMO_VERSION/mihomo-darwin-$arch-$MIHOMO_VERSION.gz"
  gzip -dc "$OUT/mihomo-$arch.gz" > "$OUT/mihomo-$arch"
done
echo "83649fde02efe951e6256e67b657ee69784984480fe9c98710fc599a2ece1c7d  $OUT/mihomo-amd64" | shasum -a 256 -c -
echo "059cdc6ea7b10b4fdbf61be6541160a833a095f53ba1618aec3363a8c37c0f05  $OUT/mihomo-arm64" | shasum -a 256 -c -
lipo -create "$OUT/mihomo-amd64" "$OUT/mihomo-arm64" -output "$APP/Contents/Resources/mihomo"
chmod +x "$APP/Contents/Resources/mihomo"
lipo -info "$APP/Contents/Resources/mihomo"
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
<key>CFBundleIconFile</key><string>AppIcon</string>
</dict></plist>
PLIST
codesign --force --deep --sign - "$APP"
codesign --verify --deep --strict "$APP"
mkdir -p "$OUT/shots"
"$APP/Contents/MacOS/FlinkVPN" --snapshot "$OUT/shots" || true
ls -la "$OUT/shots"
# Free runner disk before dmg (hdiutil No space left, 2026-12-25):
# drop build intermediates + per-arch mihomo downloads.
rm -rf .build "$OUT/mihomo-amd64" "$OUT/mihomo-arm64" "$OUT/AppIcon.iconset"
ditto -c -k --keepParent "$APP" "$OUT/FlinkVPN-mac-$VERSION.zip"
# Explicit image size: default hdiutil sizing exhausted runner
# disk twice (No space left, 2026-12-25).
rm -rf "$HOME/Library/Caches/org.swift.swiftpm" "$HOME/.cache" 2>/dev/null || true
hdiutil create -volname FlinkVPN -srcfolder "$APP" -ov -format UDZO -size 400m "$OUT/FlinkVPN-mac-$VERSION.dmg"
shasum -a 256 "$OUT/FlinkVPN-mac-$VERSION.zip" "$OUT/FlinkVPN-mac-$VERSION.dmg"
ls -la "$OUT"
