# ARD Display — Product Context

- **Product:** ARD (Android Remote Display), a Rust-powered low-latency remote monitor turning an Android tablet into a primary or secondary display for Linux (Hyprland VAAPI) and macOS (ScreenCaptureKit + VideoToolbox).
- **Platform:** Android (Jetpack Compose, Material 3, Android 10–16, tablet portrait & landscape primary targets).
- **Audience & Scene:** Developers and creators using a tablet on a desk over USB (`adb reverse`) or local Wi-Fi as a daily laptop monitor — rotating freely between landscape coding and portrait reading, switching display/bitrate/audio profiles without editing global settings.
- **Core Jobs:**
  1. Connect in one tap to USB or paired Wi-Fi (Auto-IP) display profiles.
  2. Create, edit, duplicate, and switch per-profile resolution, FPS (30–90Hz), bitrate, codec (HEVC/H.264), orientation mode (Auto/Landscape/Portrait), scale, touch/trackpad, and audio (Off / Stereo / 5.1 / 7.1).
  3. Pair once via 4-digit PIN and auto-discover hosts across Wi-Fi networks via mDNS + UDP probe.
  4. Adjust live stream settings via a non-intrusive floating HUD pill during active display sessions.
  5. Connect to Sunshine hosts (PIN pairing) and to macOS Screen Sharing from the same list.
  6. Rebind touch gestures, including to custom keyboard shortcuts.
- **Brand & Visual Commitment (User-Pinned):** iOS Liquid Glass aesthetic — frosted transparency, soft lighting, cool palette of blues and grays, rounded card layout, layered depth with atmospheric background scenery, calm and informative mood, smooth rendering. Strictly no low contrast, harsh shadows, cluttered layouts, pixelation, bright neon colors, overly saturated elements, sharp edges, or watermarks.
