#!/usr/bin/env bash
set -euo pipefail

TAG="${1:-v0.7.0}"
CLEAN_VER="${TAG#v}"
ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT_DIR="$ROOT_DIR/out"
mkdir -p "$OUT_DIR"

echo "==> Packaging ARD Host ${TAG} (macOS Universal Menu Bar .app + Native CMIO Camera Extension + .dmg + .pkg)..."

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

# 2. Build Universal Native CoreMediaIO Camera System Extension (arm64 + x86_64)
echo "==> Building native CMIOExtension (com.ard.host.camera.systemextension)..."
CAM_EXT_SRC="$ROOT_DIR/macos/camera_ext/main.m"
CAM_EXT_FLAGS=(
  -fobjc-arc -O2 -Wall -Wno-unused-parameter
  -mmacosx-version-min=13.0
  -framework Foundation
  -framework CoreAudio
  -framework CoreMedia
  -framework CoreMediaIO
  -framework CoreVideo
)
clang -arch arm64  "${CAM_EXT_FLAGS[@]}" "$CAM_EXT_SRC" -o "$OUT_DIR/ard-camera-ext-arm64"
clang -arch x86_64 "${CAM_EXT_FLAGS[@]}" "$CAM_EXT_SRC" -o "$OUT_DIR/ard-camera-ext-x86_64"
lipo -create "$OUT_DIR/ard-camera-ext-arm64" "$OUT_DIR/ard-camera-ext-x86_64" -output "$OUT_DIR/ard-camera-ext"
chmod +x "$OUT_DIR/ard-camera-ext"
file "$OUT_DIR/ard-camera-ext"

# 2b. Build Universal Native CoreAudio Virtual Mic AudioServerPlugIn (ARDMic.driver)
echo "==> Building native CoreAudio HAL Virtual Mic (ARDMic.driver)..."
MIC_DRV_SRC="$ROOT_DIR/macos/audio_driver/ard_mic_driver.c"
MIC_DRV_FLAGS=(
  -bundle -O2 -Wall -Wno-unused-parameter
  -mmacosx-version-min=13.0
  -framework CoreAudio
  -framework CoreFoundation
)
clang -arch arm64  "${MIC_DRV_FLAGS[@]}" "$MIC_DRV_SRC" -o "$OUT_DIR/ard-mic-arm64"
clang -arch x86_64 "${MIC_DRV_FLAGS[@]}" "$MIC_DRV_SRC" -o "$OUT_DIR/ard-mic-x86_64"
lipo -create "$OUT_DIR/ard-mic-arm64" "$OUT_DIR/ard-mic-x86_64" -output "$OUT_DIR/ARDMic"
file "$OUT_DIR/ARDMic"

MIC_DRV="$OUT_DIR/ARDMic.driver"
rm -rf "$MIC_DRV"
mkdir -p "$MIC_DRV/Contents/MacOS"
cp "$OUT_DIR/ARDMic" "$MIC_DRV/Contents/MacOS/ARDMic"
cat > "$MIC_DRV/Contents/Info.plist" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>CFBundleDevelopmentRegion</key>
  <string>en</string>
  <key>CFBundleExecutable</key>
  <string>ARDMic</string>
  <key>CFBundleIdentifier</key>
  <string>com.ard.host.mic.driver</string>
  <key>CFBundleInfoDictionaryVersion</key>
  <string>6.0</string>
  <key>CFBundleName</key>
  <string>ARDMic</string>
  <key>CFBundlePackageType</key>
  <string>BNDL</string>
  <key>CFBundleShortVersionString</key>
  <string>${CLEAN_VER}</string>
  <key>CFBundleVersion</key>
  <string>${CLEAN_VER}</string>
  <key>CFPlugInFactories</key>
  <dict>
    <key>4F8E9C12-7A3B-4D65-91E2-8C0B4E73A101</key>
    <string>ARDMic_Create</string>
  </dict>
  <key>CFPlugInTypes</key>
  <dict>
    <key>443ABAB8-E7B3-491A-B985-BEB9187030DB</key>
    <array>
      <string>4F8E9C12-7A3B-4D65-91E2-8C0B4E73A101</string>
    </array>
  </dict>
  <key>AudioServerPlugIn_MachServices</key>
  <array/>
</dict>
</plist>
EOF
codesign --force --sign - "$MIC_DRV"

# 3. Assemble ARD Host.app bundle (native Menu Bar app + bundled adb + embedded CMIO Camera Extension)
APP="$OUT_DIR/ARD Host.app"
CAM_EXT="$APP/Contents/Library/SystemExtensions/com.ard.host.camera.systemextension"
rm -rf "$APP"
mkdir -p "$APP/Contents/MacOS" "$APP/Contents/Resources" "$CAM_EXT/Contents/MacOS"

cp "$OUT_DIR/ard-host" "$APP/Contents/MacOS/ard-host"
cp "$OUT_DIR/adb" "$APP/Contents/MacOS/adb"
cp "$OUT_DIR/AppIcon.icns" "$APP/Contents/Resources/AppIcon.icns"
cp -R "$MIC_DRV" "$APP/Contents/Resources/ARDMic.driver"
cp "$OUT_DIR/ard-camera-ext" "$CAM_EXT/Contents/MacOS/com.ard.host.camera"
chmod +x "$APP/Contents/MacOS/ard-host" "$APP/Contents/MacOS/adb" "$CAM_EXT/Contents/MacOS/com.ard.host.camera"

cat > "$CAM_EXT/Contents/Info.plist" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>CFBundleDisplayName</key>
  <string>ARD Tablet Camera</string>
  <key>CFBundleExecutable</key>
  <string>com.ard.host.camera</string>
  <key>CFBundleIdentifier</key>
  <string>com.ard.host.camera</string>
  <key>CFBundleInfoDictionaryVersion</key>
  <string>6.0</string>
  <key>CFBundleName</key>
  <string>ARD Tablet Camera</string>
  <key>CFBundlePackageType</key>
  <string>SYSX</string>
  <key>CFBundleShortVersionString</key>
  <string>${CLEAN_VER}</string>
  <key>CFBundleVersion</key>
  <string>${CLEAN_VER}</string>
  <key>LSMinimumSystemVersion</key>
  <string>13.0</string>
  <key>CMIOExtension</key>
  <dict>
    <key>CMIOExtensionMachServiceName</key>
    <string>com.ard.host.camera</string>
  </dict>
  <key>NSSystemExtensionUsageDescription</key>
  <string>Provides the native 'ARD Tablet Camera' virtual webcam from your connected Android tablet.</string>
</dict>
</plist>
EOF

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
  <string>ard-host</string>
  <key>CFBundleIconFile</key>
  <string>AppIcon</string>
  <key>CFBundlePackageType</key>
  <string>APPL</string>
  <key>LSMinimumSystemVersion</key>
  <string>13.0</string>
  <key>LSUIElement</key>
  <true/>
  <key>NSHighResolutionCapable</key>
  <true/>
  <key>NSScreenCaptureUsageDescription</key>
  <string>ARD Host needs Screen Recording permission to capture the virtual display and system audio for your Android tablet.</string>
  <key>NSAudioCaptureUsageDescription</key>
  <string>ARD Host uses macOS System Audio Tap to stream Mac system audio to your connected Android tablet.</string>
  <key>NSCameraUsageDescription</key>
  <string>ARD Host feeds video from your Android tablet into the ARD Tablet Camera virtual webcam.</string>
  <key>NSLocalNetworkUsageDescription</key>
  <string>ARD Host discovers and streams low-latency video, audio, and webcam feeds with your paired Android tablet.</string>
  <key>NSBonjourServices</key>
  <array>
    <string>_ard._tcp</string>
  </array>
</dict>
</plist>
EOF

# 4. Bundle one-command Hackintosh/SIP-off Native Virtual Camera enabler script
cat > "$APP/Contents/Resources/enable-macos-camera.sh" <<'ENABLER'
#!/usr/bin/env bash
set -euo pipefail

APP="/Applications/ARD Host.app"
EXT="$APP/Contents/Library/SystemExtensions/com.ard.host.camera.systemextension"
CERT_NAME="ARD Local Dev"

if [[ ! -d "$APP" ]]; then
  echo "ERROR: Please move 'ARD Host.app' into /Applications first."
  exit 1
fi

echo "==> [1/4] Enabling macOS System Extension developer mode (requires SIP disabled)..."
sudo systemextensionsctl developer on

echo "==> [2/4] Ensuring local self-signed Code Signing certificate '${CERT_NAME}'..."
if ! security find-identity -v -p codesigning | grep -q "\"${CERT_NAME}\""; then
  TMPD="$(mktemp -d)"
  trap 'rm -rf "$TMPD"' EXIT
  cat > "$TMPD/cert.cfg" <<'CFG'
[req]
distinguished_name = dn
prompt = no
[dn]
CN = ARD Local Dev
[ext]
keyUsage = digitalSignature
extendedKeyUsage = codeSigning
basicConstraints = CA:false
CFG
  openssl req -x509 -newkey rsa:2048 -nodes \
    -keyout "$TMPD/key.pem" -out "$TMPD/cert.pem" \
    -days 3650 -config "$TMPD/cert.cfg" -extensions ext >/dev/null 2>&1
  openssl pkcs12 -export -legacy -passout pass:arddev \
    -inkey "$TMPD/key.pem" -in "$TMPD/cert.pem" -out "$TMPD/cert.p12" >/dev/null 2>&1 || \
  openssl pkcs12 -export -passout pass:arddev \
    -inkey "$TMPD/key.pem" -in "$TMPD/cert.pem" -out "$TMPD/cert.p12" >/dev/null 2>&1
  sudo security import "$TMPD/cert.p12" -k /Library/Keychains/System.keychain -P arddev -T /usr/bin/codesign
  sudo security add-trusted-cert -d -r trustRoot -k /Library/Keychains/System.keychain "$TMPD/cert.pem"
fi

echo "==> [3/4] Signing ARD Host.app & native CMIOExtension with '${CERT_NAME}'..."
ENT_DIR="$(mktemp -d)"
cat > "$ENT_DIR/app.entitlements" <<'EAPP'
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>com.apple.developer.system-extension.install</key>
  <true/>
</dict>
</plist>
EAPP

cat > "$ENT_DIR/ext.entitlements" <<'EEXT'
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>com.apple.security.app-sandbox</key>
  <true/>
</dict>
</plist>
EEXT

sudo codesign --force --options runtime --entitlements "$ENT_DIR/ext.entitlements" --sign "$CERT_NAME" "$EXT"
sudo codesign --force --options runtime --entitlements "$ENT_DIR/app.entitlements" --sign "$CERT_NAME" "$APP"
rm -rf "$ENT_DIR"

echo "==> [4/4] Launching ARD Host.app — click Menu Bar icon -> 'Install / Enable Virtual Camera…'!"
pkill -x ard-host >/dev/null 2>&1 || true
open -a "$APP"
echo "Done! Once approved in System Settings -> Privacy & Security, 'ARD Tablet Camera' appears in Zoom/Meet/Chrome/FaceTime."
ENABLER
chmod +x "$APP/Contents/Resources/enable-macos-camera.sh"

# Ad-hoc sign for distribution bundle (users with SIP off run enable-macos-camera.sh once for CMIOExtension)
codesign --force --sign - "$CAM_EXT"
codesign --force --sign - "$APP"

# 5. Build macOS Universal DMG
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

# 6. Build macOS Universal PKG Installer (installs /Applications/ARD Host.app + /usr/local/bin/ard-host + ARDMic.driver)
PKG_ROOT="$OUT_DIR/pkg_root"
PKG_SCRIPTS="$OUT_DIR/pkg_scripts"
rm -rf "$PKG_ROOT" "$PKG_SCRIPTS"
mkdir -p "$PKG_ROOT/Applications" "$PKG_ROOT/Library/Audio/Plug-Ins/HAL" "$PKG_SCRIPTS"
cp -R "$APP" "$PKG_ROOT/Applications/"
cp -R "$MIC_DRV" "$PKG_ROOT/Library/Audio/Plug-Ins/HAL/"

cat > "$PKG_SCRIPTS/postinstall" <<'POST'
#!/usr/bin/env bash
mkdir -p /usr/local/bin
ln -sf "/Applications/ARD Host.app/Contents/MacOS/ard-host" /usr/local/bin/ard-host
killall -9 coreaudiod >/dev/null 2>&1 || true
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
