#!/usr/bin/env bash
set -euo pipefail

if [[ "$(uname -s)" != "Darwin" ]]; then
  echo "This script is intended to run on macOS (Hackintosh or Apple Silicon)." >&2
  exit 1
fi

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
INSTALL_DIR="$HOME/.local/bin"
DIST_DIR="$ROOT_DIR/dist"
mkdir -p "$INSTALL_DIR" "$DIST_DIR"

if ! xcode-select -p >/dev/null 2>&1; then
  echo "ERROR: Xcode Command Line Tools not found. Run: xcode-select --install" >&2
  exit 1
fi

if ! command -v cargo >/dev/null 2>&1; then
  echo "ERROR: Rust/Cargo not found. Install via: curl --proto '=https' --tlsv1.2 -sSf https://sh.rustup.rs | sh" >&2
  exit 1
fi

echo "==> [1/3] Building ard-host for macOS (ScreenCaptureKit + VideoToolbox + built-in CGVirtualDisplay)..."
cd "$ROOT_DIR"
cargo build -p ard-host --release

cp "$ROOT_DIR/target/release/ard-host" "$DIST_DIR/ard-host.tmp"
mv -f "$DIST_DIR/ard-host.tmp" "$DIST_DIR/ard-host"
cp "$DIST_DIR/ard-host" "$INSTALL_DIR/ard-host.tmp"
mv -f "$INSTALL_DIR/ard-host.tmp" "$INSTALL_DIR/ard-host"
chmod +x "$DIST_DIR/ard-host" "$INSTALL_DIR/ard-host"

echo "==> [2/3] Cleaning Rust target/ cache..."
cargo clean

if [[ "${1:-}" == "--autostart" ]]; then
  echo "==> [3/3] Installing macOS LaunchAgent (auto-start on login)..."
  PLIST="$HOME/Library/LaunchAgents/com.ard.host.plist"
  mkdir -p "$HOME/Library/LaunchAgents" "$HOME/Library/Logs"
  cat > "$PLIST" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>Label</key>
  <string>com.ard.host</string>
  <key>ProgramArguments</key>
  <array>
    <string>$INSTALL_DIR/ard-host</string>
    <string>--output</string>
    <string>virtual</string>
    <string>--port</string>
    <string>48100</string>
  </array>
  <key>EnvironmentVariables</key>
  <dict>
    <key>PATH</key>
    <string>/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin</string>
  </dict>
  <key>RunAtLoad</key>
  <true/>
  <key>KeepAlive</key>
  <true/>
  <key>StandardOutPath</key>
  <string>$HOME/Library/Logs/ard-host.log</string>
  <key>StandardErrorPath</key>
  <string>$HOME/Library/Logs/ard-host.log</string>
</dict>
</plist>
EOF
  launchctl unload "$PLIST" >/dev/null 2>&1 || true
  launchctl load -w "$PLIST"
  echo "    LaunchAgent loaded: $PLIST"
  echo "    Logs (including Wi-Fi 4-digit PIN): tail -f ~/Library/Logs/ard-host.log"
else
  echo "==> [3/3] Done!"
fi

echo ""
echo "================================================================"
echo "  ARD Host for macOS ready!"
echo "  Binary: $INSTALL_DIR/ard-host"
echo ""
echo "  Run with built-in Virtual Display (no BetterDisplay needed):"
echo "    $INSTALL_DIR/ard-host --output virtual --port 48100"
echo ""
echo "  Or mirror your main physical screen instead:"
echo "    $INSTALL_DIR/ard-host --output main --port 48100"
echo ""
echo "  Optional USB cable mode: brew install android-platform-tools"
echo "  First run: grant Screen Recording + Accessibility in"
echo "             System Settings -> Privacy & Security."
echo "================================================================"
