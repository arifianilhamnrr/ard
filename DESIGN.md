# ARD Display — Design System (`Liquid Glass`)

## Visual World
- **Mode:** Operate (native Android Jetpack Compose + Material 3).
- **Direction (Pinned):** iOS Liquid Glass adapted for Android tablets — frosted cool-tinted translucent surfaces with soft top-edge specular sheen and diagonal refractive rim strokes floating over a serene, blurred cool blue-gray misty alpine/fjord backdrop.
- **Adaptive Schemes:** Supports both **Arctic Dusk** (Dark) and **Glacial Mist** (Light) automatically following system theme.

## Color Tokens (`LiquidGlassTheme.kt`)

| Role | Arctic Dusk (Dark) | Glacial Mist (Light) | Usage |
|---|---|---|---|
| `canvasBase` | `#0E141D` | `#E8EEF6` | Backdrop base under two soft blue blooms |
| `deepSurface` | `#17202C` | `#F5F8FC` | Panels, cards, dialogs |
| `innerFill` / `hairline` | `#14E6F0FF` / `#3DD4E4FF` | `#0F17324F` / `#2E17324F` | Secondary controls and their outline |
| `textPrimary` | `#F1F6FB` | `#122131` | Headings, labels |
| `textSecondary` / `textMuted` | `#C0D0E3` / `#90A5BD` | `#395069` / `#536B85` | Metadata and hints (≥4.5:1) |
| `accent` | `#5B9BEA` (`onAccent #06111F`) | `#2D6CA6` | Primary action, selection |
| `statusOnline` / `Warm` / `Danger` | `#6FCFAB` / `#E0B36A` / `#EC8C8C` | `#237A62` / `#8A5F17` / `#B64343` | State and destructive actions |

## Geometry, Typography & Layout
- **Radii:** 24dp navigation rail, 22dp panels and dialogs, 14dp fields and list rows, full pill for buttons and chips.
- **Type:** Geist, 24 / 20 / 16 / 14 / 13 / 12sp. Nothing below 12sp. Geist Mono only for addresses, resolutions and measurements.
- **Touch:** buttons ≥44dp, fields ≥48dp, gesture rows ≥56dp.
- **Layout (`ui/`):** navigation rail plus content from 840dp wide, stacked below that. Option sets wrap (`ChoiceRow`), they never scroll sideways. Dialogs are opaque with a fixed header and footer.
- **Backdrop:** soft cool light only; no hard shapes behind content.
