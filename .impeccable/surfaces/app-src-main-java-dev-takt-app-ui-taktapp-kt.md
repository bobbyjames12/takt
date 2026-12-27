---
version: 1
slug: "app-src-main-java-dev-takt-app-ui-taktapp-kt"
primary_target: "app/src/main/java/dev/takt/app/ui/TaktApp.kt"
related_targets: []
---

# Surface Brief — ТАКТ Android App Shell & Primary Screens

- **Scope:** Native Android Jetpack Compose app (`app/src/main/java/dev/takt/app/ui/`), 5 primary tabs (`Сегодня`, `Сон`, `Тренировки`, `Дневник`, `Датчики`) + Workout Detail (GPS map, splits, HR zones, swim laps) + Smart Alarm + Settings/AI Config.
- **Mode:** operate
- **Audience & Job:** Single owner checking morning recovery after WHOOP light-sleep wake-up, glancing at auto-synced Redmi Watch 6 Lite runs/swims/workouts, logging yesterday in 1–2 sentences of free-form Russian for DeepSeek AI correlation analysis, and verifying seamless BLE health.
- **Constraints:** Android Material 3 navigation/gestures/insets/48dp targets; dark-only first-class obsidian palette; ultra-minimal Russian copy (numbers & visual bars replace text); `tnum` tabular numerals everywhere.

## Direction contract

- **THESIS:** Combine the crisp 2×2 + modular block clarity of a dark instrument grid with Apple-grade minimalist restraint and silence—stripping verbose prose so every biometric metric, sleep stage, and running split reads in under a second. Refuses noisy circular progress rings, glowing neon accents, and text-heavy dashboard cards.
- **OWN-WORLD:** Deep obsidian ground (`#000000` / `#0A0B0E`) with softly elevated charcoal-graphite cards (`#15171C`, `#1E2128`), `16–20 dp` corners, razor-thin `#252932` hairline borders, pure alabaster figures (`#F5F7FA`), quiet slate labels (`#8B92A0`), and calibrated vital hues strictly bound to domain meaning: Recovery Emerald (`#30D158`), Sleep Azure (`#0A84FF`), Effort Tangerine (`#FF9F0A`), Alarm Amber (`#FFD60A`), Alert Coral (`#FF453A`).
- **STORY:** User wakes to WHOOP vibration, opens `Сегодня`, immediately sees 4 calm vitals (Восстановление, Сон, Нагрузка, Стресс), sees their latest Redmi Watch run already synced without tapping Refresh, taps once to inspect GPS map & km splits or dictate/write yesterday's journal note for DeepSeek AI correlation analysis.
- **FIRST VIEWPORT:** Minimal top bar (`ТАКТ` + two quiet live dot pills for WHOOP & Redmi battery/state), 2×2 modular vital blocks with huge tabular figures and micro-bars (no paragraphs), full-width last workout block with inline pace/zone bars, compact AI journal block with parsed factor chips, one-tap Light-sleep Smart Alarm row, anchored by a 5-destination Material 3 dark bottom NavigationBar.
- **FORM:** Competitor challenger `digital-design-canon-dark-first-developer-console` (Choice #3 «Графитовая консоль», steered by user toward Apple minimalist quietness & minimal copy), seed:68ad8cd80df56472.
- **FINISH:** "unreviewed and undocumented is unfinished; this build ends with the finish review, the verdict, DESIGN.md, and every shipping raster carrying its provenance"
