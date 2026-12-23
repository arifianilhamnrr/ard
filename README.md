<p align="center">
  <img src="assets/ard-logo.png" width="128" height="128" alt="ARD Logo" />
</p>

# ARD — Android Remote Display (Rust)

> Editable vector logo source: [`assets/ard-logo.figcraft`](assets/ard-logo.figcraft) (designed in FigCraft) · Prebuilt **macOS Universal `.dmg` / `.pkg`** (with bundled `adb` + built-in Virtual Display), **Linux host**, and **~2.7 MB Android `.apk`** are built automatically via GitHub Actions on every `v*` tag release.

Low-latency remote display stack written in Rust for using an Android tablet as a primary or secondary monitor over **USB (`adb reverse`)** or **local Wi-Fi**. The same Android app also connects to **Sunshine** and to **macOS Screen Sharing**.

- **Three kinds of connection:** our ARD Host (virtual second display), any Sunshine server (PIN pairing, GameStream protocol), or the Screen Sharing built into macOS.
- **Rebindable gestures:** every one-, two-, three- and four-finger gesture can be mapped to a click, drag, scroll, pan, zoom or any keyboard shortcut.

- **Live Auto-Rotate (Portrait ↔ Landscape):** Rotating the tablet dynamically resizes the virtual/host monitor and reconfigures the hardware video pipeline without disconnecting.
- **Per-Profile Configuration:** Independent profiles for resolution (Match Tablet Native or Custom), refresh rate (30–90Hz), bitrate (2–80 Mbps), codec (HEVC / H.264), orientation mode (Auto / Landscape / Portrait), display scale, input mode (Direct Touch / Trackpad), and audio mode (Off / Stereo / 5.1 / 7.1).
- **Cross-Platform Hardware-Accelerated Host (`ard-host`):**
  - **Linux (Hyprland / Wayland):** 2-slot native tiled DMA-BUF `zwlr_screencopy` + single-pass `libva` VPP + AMD/Intel **VAAPI** hardware encode (`h264_vaapi` / `hevc_vaapi`) + adaptive idle FPS (drops to 3 FPS when static, `<0.1ms` HID wakeup) + PipeWire Opus surround audio + System Tray (`StatusNotifierItem`) + live CPU/GPU temperature telemetry.
  - **macOS (Hackintosh & Apple Silicon):** **Built-in Native Virtual Display (`CGVirtualDisplay`)** — creates & live-resizes its own virtual monitor (Portrait/Landscape + HiDPI) **without needing BetterDisplay** — paired with zero-copy **ScreenCaptureKit** + **VideoToolbox** hardware encode (`H.264` / `HEVC`) + CoreGraphics `CGEvent` input.
- **Slim Android Client (`~3.4 MB` APK):** Thin Kotlin + Jetpack Compose client with AGSL **Liquid Glass** surfaces, hardware `MediaCodec` decoder, Opus audio, live host temperature HUD, and 4-digit PIN pairing with automatic mDNS / UDP IP resolution.

## Project Layout

- `crates/ard-proto` — Shared binary wire protocol & profile schema.
- `crates/ard-host` — Cross-platform host daemon (`src/linux/` & `src/macos/`).
- `crates/ard-android-core` — Android Rust engine compiled to `libard_core.so` (JNI), including the Sunshine stream via `moonlight-common-c`.
- `third_party/moonlight-common-c` — git submodule (GPL-3.0), the streaming protocol used by Moonlight.
- `android/` — Kotlin + Jetpack Compose client: `gesture/` (engine and settings), `session/` (one per protocol), `moonlight/` (Sunshine pairing and HTTP), `vnc/` (RFB client), `ui/`.
- `scripts/build-all.sh` — Builds Linux host + Android core + slim R8 release APK, runs `cargo clean`, and pushes/installs via ADB.
- `scripts/install-macos.sh` — One-command macOS builder/installer (with optional `--autostart` LaunchAgent).

## Gestures

Open **Gestures** on the home screen (or the *Gestures* tile on the in-stream panel) and tap any row to change it. Defaults:

| Gesture | Default |
|---|---|
| Tap / double tap | Left click / double click |
| **Tap, then hold and drag** | Drag with the left button (select text, move a window) |
| Drag | Scroll (in trackpad mode it moves the pointer) |
| Hold, then drag / long press | Drag / right click |
| Two-finger tap / drag / pinch | Right click / scroll (pan when zoomed) / zoom the view |
| Three-finger tap / swipes | Show controls / Ctrl + arrow keys |
| Four-finger tap | Keyboard |

Timing (double-tap window, hold and long-press delays), scroll and pointer speed, and natural scrolling are adjustable on the same page.

## Sunshine

1. Install [Sunshine](https://github.com/LizardByte/Sunshine) on the computer and open its web page (`https://localhost:47990`) once to set a password.
2. In ARD, **Add connection → Sunshine**, enter the computer's IP (or pick it from *Found on this network*) and tap **Pair with PIN**.
3. Type the PIN shown on the tablet into Sunshine's **PIN** page, then **Connect**.

H.264 and HEVC video with stereo sound. The tablet's camera and microphone are ARD Host features and are not sent to Sunshine. Sunshine streams over UDP, so it needs Wi-Fi (or USB tethering), not `adb reverse`.

## macOS Screen Sharing

Nothing to install on the Mac: turn on **System Settings → General → Sharing → Screen Sharing** (or Remote Management), then **Add connection → Mac Screen Sharing** and log in with your Mac user name and password. The password is encrypted with the Android Keystore. If ⌘ shortcuts do not behave, change *Command key is sent as* on the connection.

This is the VNC-based Screen Sharing service, not AirPlay "Screen Mirroring": the tablet shows and controls the Mac's existing screen. It has no sound, and it is less fluid than ARD Host or Sunshine.

## Quick Start

### 1. Run Host on Linux (Hyprland)
```bash
./dist/ard-host --output HEADLESS-TAB --port 48100
```
Plug in your tablet via USB (with USB debugging enabled) — `ard-host` automatically maintains `adb reverse tcp:48100 tcp:48100`. For Wi-Fi, tap **Scan Wi-Fi** on the tablet and enter the 4-digit PIN shown in the tray/terminal once.

### 2. Build & Run Host on macOS (Hackintosh / Apple Silicon) — Built-in Virtual Display!
Requires Xcode Command Line Tools (`xcode-select --install`) and Rust (`rustup`):
```bash
git clone --recurse-submodules https://github.com/arifianilhamnrr/ard.git
cd ard
chmod +x scripts/install-macos.sh
./scripts/install-macos.sh            # build + install + cargo clean
# or install with login auto-start:
./scripts/install-macos.sh --autostart
```
Run manually with the **built-in virtual monitor** (no BetterDisplay needed!):
```bash
~/.local/bin/ard-host --output virtual --port 48100
```
Or mirror your physical screen instead:
```bash
~/.local/bin/ard-host --output main --port 48100
```
- **Permissions (first run only):** Grant **Screen Recording** and **Accessibility** to your Terminal / `ard-host` in **System Settings → Privacy & Security**.
- **Wi-Fi Pairing:** Works out of the box via macOS built-in `dns-sd` (mDNS) + UDP `48101` — enter the 4-digit PIN printed in terminal (or `~/Library/Logs/ard-host.log`) once on the tablet.
- **USB Cable Mode (optional):** `brew install android-platform-tools` so `ard-host` can automatically maintain `adb reverse tcp:48100 tcp:48100`.

### 3. Rebuild Everything (Linux + Slim Android APK)
```bash
./scripts/build-all.sh --push
```
(Automatically runs `cargo clean` after copying `dist/ard-host` and `libard_core.so`, and outputs a ~2.6 MB R8-minified APK.)

### 4. Tests
```bash
cargo test                                   # protocol and stream crypto
cd android && gradle testDebugUnitTest       # gesture engine and VNC client
```
`SunshineLiveTest` and `RfbLiveTest` run against real servers when the environment variables described at the top of each file are set, and are skipped otherwise.

## License note

`moonlight-common-c` is GPL-3.0 and is linked into the Android app, so a distributed APK is a GPL-3.0 combined work: ship it with its source available. The host daemon (`ard-host`) does not include it.
