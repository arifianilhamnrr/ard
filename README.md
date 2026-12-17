# ARD — Android Remote Display (Rust)

Low-latency remote display stack written in Rust for using an Android tablet as a primary or secondary monitor over **USB (`adb reverse`)** or **local Wi-Fi**, with:

- **Live Auto-Rotate (Portrait ↔ Landscape):** Rotating the tablet dynamically resizes the virtual/host monitor and reconfigures the hardware video pipeline without disconnecting.
- **Per-Profile Configuration:** Independent profiles for resolution (Match Tablet Native or Custom), refresh rate (30–90Hz), bitrate (2–80 Mbps), codec (HEVC / H.264), orientation mode (Auto / Landscape / Portrait), display scale, and input mode (Direct Touch / Trackpad).
- **Cross-Platform Hardware-Accelerated Host (`ard-host`):**
  - **Linux (Hyprland / Wayland):** `zwlr_screencopy_manager_v1` capture + AMD/Intel **VAAPI** hardware encode (`h264_vaapi` / `hevc_vaapi`) + `hyprctl` live resize + Wayland virtual pointer & keyboard.
  - **macOS (Hackintosh & Apple Silicon):** Native **ScreenCaptureKit** (zero-copy NV12) + **VideoToolbox** hardware encode (`H.264` / `HEVC`) + CoreGraphics `CGEvent` input — no heavy FFmpeg dependency.
- **Zero-Setup USB (`adb reverse`) + Wi-Fi Auto-Discovery:** `ard-host` automatically maintains `adb reverse tcp:48100 tcp:48100` whenever the tablet is plugged in and broadcasts a UDP LAN beacon on port `48101`.

## Project Layout

- `crates/ard-proto` — Shared binary wire protocol & profile schema.
- `crates/ard-host` — Cross-platform host daemon (`src/linux/` & `src/macos/`).
- `crates/ard-android-core` — Android Rust engine compiled to `libard_core.so` (JNI).
- `android/` — Thin Kotlin + Jetpack Compose Android client (`MediaCodec` HW decoder, live auto-rotate, HUD overlay).
- `scripts/build-all.sh` — Builds host + Android core + APK, runs `cargo clean`, and optionally installs via ADB.

## Quick Start

### 1. Run Host on Linux (Hyprland)
```bash
./dist/ard-host --output HEADLESS-TAB --port 48100
```
Plug in your tablet via USB (with USB debugging enabled) — `ard-host` automatically sets up `adb reverse tcp:48100 tcp:48100`. Open **ARD Display** on the tablet and tap **Connect** on any USB profile.

### 2. Build & Run Host on macOS (Hackintosh / Apple Silicon)
Requires Xcode Command Line Tools (`xcode-select --install`) and Rust (`rustup`):
```bash
cargo build -p ard-host --release
cp target/release/ard-host dist/ard-host
cargo clean
./dist/ard-host --output 0 --port 48100
```
Grant **Screen Recording** and **Accessibility** permissions when prompted in macOS System Settings. For portrait/landscape virtual display resizing on macOS, pairing `ard-host` with a virtual display (e.g. BetterDisplay) works automatically.

### 3. Rebuild Everything (Linux + Android APK)
```bash
./scripts/build-all.sh --install
```
(Automatically runs `cargo clean` after copying `dist/ard-host` and `libard_core.so`.)
