# Product

<!-- impeccable:product-schema 1 -->

## Platform

android

## Stack

delegated: Native Android (Kotlin + Jetpack Compose + Material 3 + Room SQLite + Coroutines/Flow + Android BLE & CompanionDeviceManager + Protobuf-JavaLite + OkHttp) — chosen for maximum Android background BLE reliability, direct integration of the Xiaomi Protobuf protocol without Gadgetbridge middleware, exact light-sleep smart alarm scheduling, and zero cross-platform BLE bridge fragility.

## Users

Primary user: the app owner — an Android runner, swimmer, and self-tracker wearing two wearables daily: a **WHOOP 5.0 MG** band (24/7 for sleep, recovery, HRV, stress, ECG, and night biometrics) and a **Redmi Watch 6 Lite** (for GPS running, pool swimming, and active workouts). Used throughout the day: morning wake-up via light-sleep smart alarm, morning recovery check, logging yesterday's lifestyle/habits in free-form Russian text, coming home from a run/swim expecting workouts to be synced silently without manual refresh, and reviewing AI-analyzed correlations.

## Product Purpose

A single, local-first personal health and training Android app (**ТАКТ** / working project name `takt`, renameable) that replaces OpenStrap's UI and removes all third-party bridge apps (no Gadgetbridge, no Mi Fitness, no WHOOP subscription). Success means zero-friction background reliability: go for a run or swim, come home, wash hands, open the app — and the workout, merged strain, sleep, recovery, and AI insights are already there without manual reconnects, sync errors, or juggling multiple apps.

## Positioning

Combines full local-first OpenStrap-grade physiological algorithms for WHOOP 5.0 MG (sleep staging, HRV, RHR, Recovery, Strain, Stress, SpO2, Skin Temp, Respiratory Rate, ECG, Circadian/Sleep Debt) with direct native Redmi Watch 6 Lite GPS/swimming workout sync in one unified Android app — paired with a WHOOP-surpassing free-form Russian AI Journal that structures natural-language daily reflections into tracked behavioral factors and statistical biometric correlations, plus a Light-sleep haptic Smart Alarm.

## Operating Context

- **Morning (dark bedroom, waking up):** Light-sleep Smart Alarm triggers WHOOP 5.0 MG haptic vibration (with gentle phone sound fallback) inside the user's wake window; immediately after waking, the user checks Recovery, Sleep stages, HRV, and writes a quick free-form Russian journal entry about yesterday (e.g. "съел пиццу на ночь, переел, выпил много кофе, поздно лег").
- **Daytime / Training:** User wears Redmi Watch 6 Lite for running (GNSS route, pace, cadence) and pool swimming (laps, strokes, SWOLF) alongside WHOOP 5.0 MG. Upon returning home into phone Bluetooth range, Android `CompanionDeviceService` + BLE foreground service automatically reconnects, downloads new workouts, merges them with WHOOP strain/HR without double-counting, and updates daily totals silently.
- **Evening / Weekly Review:** Checking live stress, daily strain target, habit streaks, Smart Alarm schedule for tonight, and asking the connected AI analyst about multi-factor correlations between habits/journal notes and recovery/sleep metrics.

## Capabilities and Constraints

- **Confirmed capabilities:**
  - Direct BLE connection to **WHOOP 5.0 MG** (`OpenStrap/protocol` ported to Kotlin) with full on-device OpenStrap metric algorithms (Sleep staging, Recovery 0–100%, Strain 0–21, HRV RMSSD, RHR, Stress 0–3, SpO2, Skin Temperature, Respiratory Rate, Sleep Need/Debt, Circadian rhythm, MG ECG, auto-detected activities) plus user-tunable algorithm parameters.
  - Direct BLE connection to **Redmi Watch 6 Lite** (Xiaomi Protobuf BLE protocol ported natively from Gadgetbridge's Xiaomi stack, requiring one-time Mi Fitness `authKey` import) for automatic background sync of **all workout types** recorded on the watch (running, pool/open-water swimming, cycling, strength, walking, HIIT, etc.) — zero Gadgetbridge or third-party bridge app installed.
  - Dedicated **Workouts tab («Тренировки»)** recording every workout from the watch (plus WHOOP-detected workouts), with rich running & sport analytics matching WHOOP and dedicated running apps: interactive GPS route map colored by pace/HR, per-kilometer split bars, HR zone breakdown (Z1–Z5), pace/cadence/elevation charts, swim laps/strokes/SWOLF, aerobic/anaerobic Strain impact, and weekly/monthly volume totals.
  - Intelligent dual-device workout fusion (GPS/pace/cadence/swim laps/sport type from Redmi Watch + continuous HR/HRV/Strain from WHOOP without double-counting).
  - **Smart Alarm in Light sleep** (wake window, real-time night sleep-phase estimation over WHOOP 5.0 MG live stream, WHOOP haptic vibration trigger + reliable `AlarmManager` phone sound fallback).
  - **Free-form AI Journal + Habits + Correlation Engine:** Russian natural-language daily entries parsed by LLM (**DeepSeek direct API `https://api.deepseek.com/v1` as default**, with built-in switcher for OpenAI, OpenRouter, Anthropic Claude, Google Gemini, or any custom OpenAI-compatible Base URL; API key stored locally encrypted) into structured factors (food, caffeine, sleep timing, alcohol, supplements, mood, symptoms) + customizable daily habits + statistical impact engine (effect on Recovery, HRV, RHR, Deep/REM/Light sleep) + conversational AI coach/analyst.
  - **Local-first storage:** Encrypted/local Room SQLite database with full JSON/CSV/GPX export and backup.
- **Technical constraints:**
  - Android only (minSdk 29 / targetSdk 35, Android 12+ `CompanionDeviceManager` presence triggers + `connectedDevice` foreground service).
  - Language: **Russian** UI throughout, ultra-minimal copy (numbers and visuals lead; short 1–2 word labels, zero prose clutter).
  - Visual constraint explicitly set by user: **Apple-grade dark minimalism built on a clean modular block layout** (2×2 vitals grid + modular workout, journal, and alarm blocks; calm obsidian surfaces, generous whitespace, minimal text).
- **Open / undecided facts:**
  - Final app name (`ТАКТ` / `takt` is working name until user confirms or renames).
  - Exact initial WHOOP 5.0 MG and Redmi Watch 6 Lite MAC / `authKey` values (entered by user during in-app device onboarding on hardware).

## Brand Commitments

- Working name: **ТАКТ** (`takt`).
- Language: Russian UI, direct WHOOP-style concise labels and uppercase tracked section headers.
- Visual binding constraint (explicit user override): **Authentic WHOOP 5.0 / MG dark visual canon and functional layout** — iconic 3-gauge ring row (Сон / Восстановление / Нагрузка), Health Monitor (5/5 in range), Stress Monitor (0.0–3.0 curve), My Day activity feed, Electric Blue `#00A3FF` Strain rings & badges, colored-band Heart Rate Timeline + Z5–Z1 HR Zones card, Sleep Planner (Peak/Perform/Get By) + Light-sleep Smart Alarm, and center-axis diverging Journal Insights, all implemented in native Android Material 3.

## Evidence on Hand

- Reference protocol & algorithm repositories inspected in scratch workspace: `OpenStrap/protocol`, `OpenStrap/edge`, and `Gadgetbridge` (Xiaomi Protobuf BLE stack).
- No live user biometric history yet; first-run and preview states must clearly label demonstration/calibration states honestly until real WHOOP 5.0 MG and Redmi Watch 6 Lite devices are paired.

## Product Principles

1. **Zero-friction background reliability:** Connections self-heal silently via Android native BLE + CompanionDeviceManager; the user never taps "Sync" or troubleshoots disconnects.
2. **One truth across two sensors:** WHOOP owns 24/7 physiology (sleep, HRV, recovery, stress, strain baseline) and Redmi Watch owns workout kinematics (GPS route, pace, cadence, pool swimming); both fuse seamlessly without double-counting.
3. **Calm precision over dashboard noise:** Every screen answers one clear question at a glance in dark low-light environments, using real typography, tabular figures, and restraint.
4. **Natural expression into hard signal:** Writing how yesterday felt takes 10 seconds in plain Russian; AI and on-device statistics turn those words into quantified biometric impact.
5. **Local ownership and tunable science:** All raw data stays on the user's phone, and OpenStrap's peer-reviewed formulas remain transparent and adjustable.

## Accessibility & Inclusion

- High contrast in dark theme (WCAG AA ≥4.5:1 body text, ≥3:1 large numerals/graphics) optimized for low-light bedroom wake-up and outdoor post-run glancing.
- Android `sp` typography scaling (verified up to 1.3× font scale), ≥48×48 dp touch targets, system edge-to-edge insets, predictive Back gesture support, and tabular numerals for all biometric values.
