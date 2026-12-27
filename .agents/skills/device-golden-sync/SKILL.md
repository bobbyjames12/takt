---
name: device-golden-sync
description: >-
  Pull real 1 Hz WHOOP telemetry and live Room DB state from the user's Android device via ADB,
  verify raw BLE sensor fields, and deploy/verify debug builds. Use when the phone is connected via USB.
---

# Device Golden Sync & Verification

## 1. Check USB & Pull Real 1 Hz Dump
```bash
ADB="$HOME/Library/Android/sdk/platform-tools/adb"
"$ADB" devices
./tools/pull_golden_1hz.sh <SERIAL> 14
```
Outputs go to gitignored `app/src/test/local_golden_1hz/` (`real_1hz_window.csv`, `real_summaries_ref.csv`). Never commit this folder.

## 2. Verify Raw BLE Fields Before Trusting Them
Before using any new decoded byte in `WhoopDecoders.kt`:
- Check its distribution during sleep (`coarseSleepState == 2`, `motionG <= 0.03g`) vs walking/running (`motionG >= 0.2g`).
- Any byte that stays non-zero or noisy during quiet sleep (like `inner[51]`) MUST NOT be used as locomotion/cadence.

## 3. Install APK & Verify Live DB Recompute
```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
ADB="$HOME/Library/Android/sdk/platform-tools/adb"
./gradlew :app:assembleDebug --offline && \
"$ADB" -s <SERIAL> install -r app/build/outputs/apk/debug/app-debug.apk && \
"$ADB" -s <SERIAL> shell am force-stop dev.takt.app.debug && \
"$ADB" -s <SERIAL> shell am start -n dev.takt.app.debug/dev.takt.app.MainActivity
```
Inspect live Room tables (always pull `.db`, `-wal`, `-shm` together because Room uses WAL):
```bash
mkdir -p /tmp/takt_db
for f in takt_local.db takt_local.db-wal takt_local.db-shm; do
  "$ADB" -s <SERIAL> exec-out run-as dev.takt.app.debug cat "databases/$f" > "/tmp/takt_db/$f"
done
sqlite3 -header -column /tmp/takt_db/takt_local.db \
  "SELECT dateIso, recoveryPct, sleepTotalMin, deepMin, remMin, lightMin, strainScore, stressScore0To3, stressLevelRu FROM daily_summaries ORDER BY dateIso DESC LIMIT 10;"
rm -rf /tmp/takt_db
```
