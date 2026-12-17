# ARD Display — Design System (`Liquid Glass`)

## Visual World
- **Mode:** Operate (native Android Jetpack Compose + Material 3).
- **Direction (Pinned):** iOS Liquid Glass adapted for Android tablets — frosted cool-tinted translucent surfaces with soft top-edge specular sheen and diagonal refractive rim strokes floating over a serene, blurred cool blue-gray misty alpine/fjord backdrop.
- **Adaptive Schemes:** Supports both **Arctic Dusk** (Dark) and **Glacial Mist** (Light) automatically following system theme.

## Color Tokens (`LiquidGlassTheme.kt`)

| Role | Arctic Dusk (Dark) | Glacial Mist (Light) | Usage |
|---|---|---|---|
| `glassFillTop / Bottom` | `#B81A283A` → `#9E131F2F` | `#C9F9FCFF` → `#ADEBF2FA` | Primary frosted glass cards & rails |
| `glassElevatedTop / Bottom` | `#D91E2F44` → `#CC152233` | `#E8FAFCFF` → `#DCEEF4FB` | Dialogs, expanded HUD, snackbars |
| `glassSubtle` | `#66273B53` | `#78D6E3F0` | Capability pills, inactive chips, secondary controls |
| `rimStart / Mid / End` | `#5CE1EFFC` / `#1FAFC7E0` / `#3688AACB` | `#F2FFFFFF` / `#669CB6D1` / `#B3FFFFFF` | 1dp diagonal glass refraction edge |
| `textPrimary` | `#F1F6FB` | `#122131` | Headings, card titles, primary labels (≥12:1 contrast) |
| `textSecondary` | `#B8CBE0` | `#395069` | Technical metadata, secondary copy (≥6:1 contrast) |
| `textMuted` | `#8EA7C0` | `#536B85` | Quiet counts, helper text (≥4.6:1 contrast) |
| `accent` | `#78ACE0` (`onAccent: #081421`) | `#2D6CA6` (`onAccent: #F7FBFF`) | Calm glacial steel-blue primary action (zero neon) |
| `statusOnline` | `#72C8AE` | `#237A62` | Connected / paired / USB online state |
| `statusWarm` | `#DDBA74` | `#996B1B` | Pairing PIN CTA |
| `statusDanger` | `#E08585` | `#B64343` | Delete / disconnect destructive actions |

## Geometry, Typography & Native Rules
- **Radii:** `28dp` rails/dialogs/sheets, `26dp` profile cards, `16dp` inputs, `14dp` glass action pills, `999dp` capsules/chips/buttons (no sharp corners).
- **Typography:** Material 3 sans-serif hierarchy (`headlineSmall` 24sp, `titleLarge` 19sp, `titleMedium` 16sp, `bodyMedium` 14sp, `labelLarge` 13sp, `labelSmall` 11sp), with monospace reserved strictly for measurements/endpoints (`1600×2560 · 90Hz`, `192.168.0.101:48100`, `60 fps · 2 ms`).
- **Touch & Navigation:** ≥44–48dp touch targets, edge-to-edge `WindowInsets.safeDrawing`, native Material `ModalBottomSheet` for Profile Editor, adaptive 2-pane rail on landscape tablets (`>=840dp`) and single-column stack on portrait (`9:16`).
- **Assets:** `res/drawable-nodpi/bg_scenery_dark.webp` and `bg_scenery_light.webp` (generated calm blue-gray misty fjord & alpine lake backdrops, optically blurred via `Modifier.blur(14.dp)` on Android 12+).
