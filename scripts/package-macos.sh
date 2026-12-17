#!/usr/bin/env bash
set -euo pipefail

TAG="${1:-v0.5.2}"
CLEAN_VER="${TAG#v}"
ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT_DIR="$ROOT_DIR/out"
mkdir -p "$OUT_DIR"

echo "==> Packaging ARD Host ${TAG} (macOS Universal .app + .dmg + .pkg)..."

# 1. Generate AppIcon.icns from FigCraft-exported 1024x1024 PNG
ICONSET="$OUT_DIR/AppIcon.iconset"
rm -rf "$ICONSET"
mkdir -p "$ICONSET"
for sz in 16 32 128 256 512; do
  sips -z "$sz" "$sz" "$ROOT_DIR/assets/ard-logo.png" --out "$ICONSET/icon_${sz}x${sz}.png" >/dev/null
  sz2=$((sz * 2))
  sips -z "$sz2" "$sz2" "$ROOT_DIR/assets/ard-logo.png" --out "$ICONSET/icon_${sz}x${sz}@2x.png" >/dev/null
done
iconutil -c icns "$ICONSET" -o "$OUT_DIR/AppIcon.icns"

# 2. Assemble ARD Host.app bundle (with bundled adb for zero-setup USB adb reverse!)
APP="$OUT_DIR/ARD Host.app"
rm -rf "$APP"
mkdir -p "$APP/Contents/MacOS" "$APP/Contents/Resources"
cp "$OUT_DIR/ard-host" "$APP/Contents/MacOS/ard-host"
cp "$OUT_DIR/adb" "$APP/Contents/MacOS/adb"
cp "$OUT_DIR/AppIcon.icns" "$APP/Contents/Resources/AppIcon.icns"
chmod +x "$APP/Contents/MacOS/ard-host" "$APP/Contents/MacOS/adb"

cat > "$APP/Contents/MacOS/ARDHostLauncher" <<'LAUNCHER'
#!/usr/bin/env bash
DIR="$(cd "$(dirname "$0")" && pwd)"
LOG="$HOME/Library/Logs/ard-host.log"
mkdir -p "$HOME/Library/Logs"
pkill -x ard-host >/dev/null 2>&1 || true
"$DIR/ard-host" --output virtual --port 48100 >>"$LOG" 2>&1 &
HOST_PID=$!
sleep 1.4
PIN=$(grep -E "Pairing PIN" "$LOG" | tail -n 1 | sed -E 's/.*Pairing PIN[[:space:]]*:[[:space:]]*([0-9]{4}).*/\1/' || true)
if [[ -n "$PIN" ]]; then
  osascript -e "display notification \"Virtual Display + USB ADB Reverse active. Wi-Fi PIN: ${PIN}\" with title \"ARD Host Running\"" >/dev/null 2>&1 || true
else
  osascript -e "display notification \"Virtual Display + USB ADB Reverse active on port 48100.\" with title \"ARD Host Running\"" >/dev/null 2>&1 || true
fi
wait "$HOST_PID"
LAUNCHER
chmod +x "$APP/Contents/MacOS/ARDHostLauncher"

cat > "$APP/Contents/Info.plist" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>CFBundleName</key>
  <string>ARD Host</string>
  <key>CFBundleDisplayName</key>
  <string>ARD Host</string>
  <key>CFBundleIdentifier</key>
  <string>com.ard.host</string>
  <key>CFBundleVersion</key>
  <string>${CLEAN_VER}</string>
  <key>CFBundleShortVersionString</key>
  <string>${CLEAN_VER}</string>
  <key>CFBundleExecutable</key>
  <string>ARDHostLauncher</string>
  <key>CFBundleIconFile</key>
  <string>AppIcon</string>
  <key>CFBundlePackageType</key>
  <string>APPL</string>
  <key>LSMinimumSystemVersion</key>
  <string>12.3</string>
  <key>NSHighResolutionCapable</key>
  <true/>
  <key>NSScreenCaptureUsageDescription</key>
  <string>ARD Host needs Screen Recording permission to capture the virtual display for your Android tablet.</string>
  <key>NSLocalNetworkUsageDescription</key>
  <string>ARD Host discovers and streams low-latency video to your paired Android tablet over local Wi-Fi.</string>
  <key>NSBonjourServices</key>
  <array>
    <string>_ard._tcp</string>
  </array>
</dict>
</plist>
EOF

codesign --force --deep --sign - "$APP"

# 3. Build macOS Universal DMG
DMG_STAGE="$OUT_DIR/dmg_stage"
rm -rf "$DMG_STAGE"
mkdir -p "$DMG_STAGE"
cp -R "$APP" "$DMG_STAGE/"
ln -s /Applications "$DMG_STAGE/Applications"
hdiutil create \
  -volname "ARD Host ${TAG}" \
  -srcfolder "$DMG_STAGE" \
  -ov -format UDZO \
  "$OUT_DIR/ARD-Host-${TAG}-macos-universal.dmg"

# 4. Build macOS Universal PKG Installer (installs /Applications/ARD Host.app + /usr/local/bin/ard-host)
PKG_ROOT="$OUT_DIR/pkg_root"
PKG_SCRIPTS="$OUT_DIR/pkg_scripts"
rm -rf "$PKG_ROOT" "$PKG_SCRIPTS"
mkdir -p "$PKG_ROOT/Applications" "$PKG_SCRIPTS"
cp -R "$APP" "$PKG_ROOT/Applications/"

cat > "$PKG_SCRIPTS/postinstall" <<'POST'
#!/usr/bin/env bash
mkdir -p /usr/local/bin
ln -sf "/Applications/ARD Host.app/Contents/MacOS/ard-host" /usr/local/bin/ard-host
exit 0
POST
chmod +x "$PKG_SCRIPTS/postinstall"

pkgbuild \
  --root "$PKG_ROOT" \
  --scripts "$PKG_SCRIPTS" \
  --identifier com.ard.host \
  --version "${CLEAN_VER}" \
  --install-location / \
  "$OUT_DIR/ARD-Host-${TAG}-macos-universal.pkg"

ls -lh "$OUT_DIR"/*.dmg "$OUT_DIR"/*.pkg
