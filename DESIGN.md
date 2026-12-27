---
name: ТАКТ
description: "Pure OLED WHOOP 5.0 MG visual canon and native Android Compose architecture (WHOOP 5.0 MG + Redmi Watch 6 Lite + DeepSeek Direct API)."
colors:
  oled-ground: "#000000"
  tonal-well: "#101317"
  elevated-track: "#1a2028"
  internal-hairline: "#1e252e"
  nav-hairline: "#181d24"
  ink-white: "#ffffff"
  ink-primary: "#f4f7fa"
  ink-secondary: "#98a4b2"
  ink-tertiary: "#83909f"
  recovery-green: "#1cd760"
  recovery-yellow: "#f5c518"
  recovery-red: "#ff4567"
  strain-blue: "#15a0f0"
  sleep-ice: "#8db0ca"
  sleep-deep: "#5a7bff"
  sleep-rem: "#be96f5"
  zone4-orange: "#ff9f0a"
typography:
  display:
    fontFamily: "Oswald, sans-serif"
    fontSize: "44sp"
    fontWeight: 500
    lineHeight: 1.0
    letterSpacing: "-0.01em"
    fontFeature: "tnum"
  headline:
    fontFamily: "Golos Text, sans-serif"
    fontSize: "22sp"
    fontWeight: 600
    lineHeight: 1.27
    letterSpacing: "-0.02em"
    fontFeature: "tnum"
  section-header:
    fontFamily: "Golos Text, sans-serif"
    fontSize: "11sp"
    fontWeight: 600
    lineHeight: 1.36
    letterSpacing: "0.1em"
    fontFeature: "tnum"
  body:
    fontFamily: "Golos Text, sans-serif"
    fontSize: "14sp"
    fontWeight: 400
    lineHeight: 1.43
    fontFeature: "tnum"
  mono:
    fontFamily: "IBM Plex Mono, monospace"
    fontSize: "13sp"
    fontWeight: 500
    fontFeature: "tnum"
rounded:
  bar: "3dp"
  control: "10dp"
  well: "12dp"
  pill: "99dp"
spacing:
  xs: "8dp"
  sm: "12dp"
  md: "16dp"
  lg: "20dp"
components:
  tonal-well:
    backgroundColor: "{colors.tonal-well}"
    textColor: "{colors.ink-primary}"
    rounded: "{rounded.well}"
    padding: "16dp"
    border: "none"
  primary-action:
    backgroundColor: "{colors.ink-white}"
    textColor: "{colors.oled-ground}"
    rounded: "{rounded.control}"
    height: "48dp"
---

# Design System: ТАКТ (Pure OLED WHOOP 5.0 MG)

## Core Principles (Impeccable Verified)
- **Zero craft-floor violations:** No outer card borders, no colored side stripes, no Unicode glyph arrows, no AI sparkle icons, no sub-11sp micro-text, WCAG AA ≥ 5.5:1 across every ink role (`#F4F7FA`, `#98A4B2`, `#83909F`).
- **Truthful Telemetry:** Real 30-day rolling personal baselines in Health Monitor (`HealthMonitorEvaluator`), real Room hourly stress buckets (empty accumulation state when <2 buckets), largest-remainder 100%-summed HR zones, honest demo notices, and zero fake connected batteries.
- **Native Android Platform Craft:** Material 3 `TopAppBar` on detail/settings screens, `Role.Tab` navigation with native ripple, adaptive `NavigationRail` (`>= 600dp`), IME-aware bottom bar hiding, full `statusBarsPadding()` / `navigationBarsPadding()` / `displayCutoutPadding()`, ≥ 48 dp touch targets with ≥ 8 dp gaps, font-scale-safe `heightIn` + `IntrinsicSize.Min`, and merged TalkBack semantics on gauges and charts.
- **Navigation:** 2 Rounded tabs (`Главная · Спорт`). Сон, Восстановление, Давление, Вес open from Главная; Спорт includes the nightly SpO2 30-day trend (`SpO2NightAnalyzer`) above workouts. Every metric across all screens (dials, health rail, stress, recovery drivers, sleep numbers & stages, strain/calories, weight/body composition, blood pressure, SpO2) opens a unified 30-day `MetricHistoryScreen` bar chart (zone-coloured bars, right Y-axis ticks, dashed 30-day mean, sibling-metric chips). All charts share one `ScrubChartFrame` standard: press-and-hold + slide shows cursor & pill with haptics, releasing clears the selection; quick tap stays free for opening the 30-day view. The former Дневник lives as a `Дневник` list at the bottom of Главная: `Календарь` (school-diary week spread: Пн–Ср left page, Чт–Сб right page, Вс below; ruled rows «время | задача | отметка»; swipe turns weeks; weekly recurring tasks, e.g. all-day «Голодание» every Saturday, synced to the watch), `Привычки`, `Итог дня`, `Коуч`. A gear icon (and the wearable cluster on Главная) opens `Настройки`, one scrolling page: `Датчики · ИИ · Профиль`. No algorithm-tuning UI.
- **Stress curve:** WHOOP-style vertical multi-color gradient line (`0–1` blue `#15A0F0`, `1–2` silver-ice `#B8C8D8`, `2–3` orange `#FF9F0A`) with matching soft area fill and zoned endpoint dot.

## Simplicity rules («Тише и проще», Dec 2026 distill)
- Numbers and charts lead; words only name a number. No helper paragraphs, tips, instructions, or protocol trivia.
- Labels are 1–2 words. Section headers carry a trailing value only when it's a real number (e.g. `4/5`).
- Show each value once: no subtitle, verdict sentence, or second card that repeats a dial or a chart.
- Row subtitles: one short line or none. Empty states: one line (`Нет данных`, `Нет тренировок`) and at most one action.
- Plain black ground: no atmospheric tint wash. Detail screens: back arrow and a short title, no wearable cluster.
