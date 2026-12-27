# ТАКТ — Engineering & Biometric Algorithm Rules

Native Android (Kotlin / Jetpack Compose / Room) personal health app reading 1 Hz BLE telemetry from WHOOP 5.0 MG (+ Redmi Watch, Xiaomi S400, Omron M7).

## Commands
- Java 17 required: `export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home`
- Full unit + golden test suite: `./gradlew :app:testDebugUnitTest --offline`
- Build debug APK: `./gradlew :app:assembleDebug --offline`
- Pull real 1 Hz dump from phone: `./tools/pull_golden_1hz.sh <serial> 14` (saves to gitignored `app/src/test/local_golden_1hz/`)

## Architecture Map
- `app/src/main/java/dev/takt/app/compute/` — Pure JVM biometric engines (`sleep/`, `recovery/`, `strain/`, `baseline/`, `pipeline/DailyRecomputePipeline.kt`, `HrvAndStressEngine.kt`)
- `app/src/main/java/dev/takt/app/protocol/whoop/WhoopDecoders.kt` — BLE packet decoding
- `app/src/main/java/dev/takt/app/data/` — Room DB (`TaktDatabase`, `TaktEntities`, `TaktDao`), `TaktRepository`, `WhoopExportImporter`
- `app/src/test/java/dev/takt/app/scenarios/` — Calibration, invariant, streaming, and real-device replay tests

## Iron Laws for Biometric Algorithms (Zero Whack-a-Mole)

1. **Holdout-Gate Rule (No Blind Constant Tweaking):**
   - Never tune a constant or add a modifier unless it measurably improves error on a **time-split held-out period of real data** (all nights, including `< 6h`) AND preserves all technical invariants.
   - Every added mechanism must beat the simpler baseline on held-out data; if it doesn't, **delete it**.
2. **Reference vs Computed Separation:**
   - Official WHOOP export rows live in `whoop_reference_summaries` and are NEVER overwritten by TAKT's `WHOOP_1HZ` recompute. Paired dates accumulate for objective accuracy measurement.
3. **Strict Protocol & Null Parity:**
   - Unverified BLE bytes MUST NOT enter compute (e.g. `inner[51]` on WHOOP 5.0 MG is non-zero during sleep and must stay disabled; `inner[55]` `activityClass` is verified).
   - Unknown/missing sensor fields stay `null` — never coerce absent `activityClass` to `0`.
   - Real-device replay tests MUST invoke `DailyRecomputePipeline.recompute(...)` with identical `null` handling and baselines as production.
4. **Module Boundaries & Independence:**
   - **Sleep:** Separate primary metrics (onset, wake, duration, awakenings) from secondary stages (`Deep/REM/Light`). Stages must never feed back into Recovery/HRV, and nights must never be forced toward an average Deep%.
   - **Recovery:** 4 core signals (`lnRMSSD`, `RHR`, sleep sufficiency, signal quality) → one regularized mapping. Keep temp/SpO2/resp/HRR60/circadian as separate Health Monitor signals unless proven to reduce held-out MAE. Avoid hard caps that contradict real personal WHOOP nights.
   - **Stress:** Pure `HR + lnRMSSD` vs personal quiet daytime baseline. NEVER couple Stress baseline selection to `Recovery` thresholds, and never force Stress to correlate with morning Recovery.
   - **Strain:** HRR + HR-zone-integrated intensity + saturating `0..21` curve. Calibrate on HR zones (not workout mean HR) and evaluate walking vs running separately.
5. **ML Discipline:**
   - Do NOT train custom neural networks from scratch on single-user low-N data (9–30 nights).
   - Prefer regularized personal statistical models (2–4 features) for Recovery/Strain calibration.
   - Any pre-trained open-source PSG sleep model must run in shadow mode first and prove lower error on held-out real data before replacing HSMM.

## Project Skills
- `.agents/skills/biometric-eval/SKILL.md` — Run holdout & real-device evaluation before accepting algorithm edits.
- `.agents/skills/device-golden-sync/SKILL.md` — Pull real 1 Hz dumps, verify BLE fields, and deploy/check live phone DB.
