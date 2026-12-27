#!/usr/bin/env bash
# Pulls real raw 1Hz WHOOP telemetry nights/days from debug-installed TAKT (`dev.takt.app.debug`)
# into the gitignored local directory `app/src/test/local_golden_1hz/` for Golden Replay A/B testing.
#
# Usage:
#   ./tools/pull_golden_1hz.sh [device_serial] [days_back=7]
#
# Privacy: output directory is in `.gitignore` and never committed to git.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT_DIR="$REPO_ROOT/app/src/test/local_golden_1hz"
ADB="${ADB:-$HOME/Library/Android/sdk/platform-tools/adb}"
SERIAL="${1:-}"
DAYS_BACK="${2:-7}"

if [[ ! -x "$ADB" ]]; then
  ADB="$(command -v adb || true)"
fi
if [[ -z "$ADB" || ! -x "$ADB" ]]; then
  echo "ERROR: adb not found. Set ADB=/path/to/adb or install Android platform-tools." >&2
  exit 1
fi

ADB_ARGS=()
if [[ -n "$SERIAL" ]]; then
  ADB_ARGS=(-s "$SERIAL")
fi

echo "Checking connected Android device..."
if ! "$ADB" "${ADB_ARGS[@]}" get-state >/dev/null 2>&1; then
  echo "ERROR: No online ADB device found. Connect your phone via USB with USB debugging enabled." >&2
  exit 1
fi

mkdir -p "$OUT_DIR"
TMP_DB="$OUT_DIR/.tmp_takt.db"
trap 'rm -f "$TMP_DB" "$TMP_DB-wal" "$TMP_DB-shm"' EXIT

echo "Pulling dev.takt.app.debug Room database..."
DB_NAME="$("$ADB" "${ADB_ARGS[@]}" shell "run-as dev.takt.app.debug ls databases/" | tr -d '\r' | grep -E '\.db$' | head -n 1)"
if [[ -z "$DB_NAME" ]]; then
  echo "ERROR: No .db file found inside dev.takt.app.debug/databases/" >&2
  exit 1
fi

"$ADB" "${ADB_ARGS[@]}" exec-out "run-as dev.takt.app.debug cat databases/$DB_NAME" > "$TMP_DB"
"$ADB" "${ADB_ARGS[@]}" exec-out "run-as dev.takt.app.debug cat databases/${DB_NAME}-wal" > "${TMP_DB}-wal" 2>/dev/null || true
"$ADB" "${ADB_ARGS[@]}" exec-out "run-as dev.takt.app.debug cat databases/${DB_NAME}-shm" > "${TMP_DB}-shm" 2>/dev/null || true

python3 - "$TMP_DB" "$OUT_DIR" "$DAYS_BACK" <<'PYEOF'
import csv, os, sqlite3, sys, time

db_path, out_dir, days_back = sys.argv[1], sys.argv[2], int(sys.argv[3])
conn = sqlite3.connect(db_path)
cur = conn.cursor()

# Find latest sample epoch
cur.execute("SELECT MIN(epochSec), MAX(epochSec), COUNT(*) FROM biometric_samples")
row = cur.fetchone()
if not row or not row[1]:
    print("No biometric_samples rows found in DB.")
    sys.exit(0)

min_ep, max_ep, total_cnt = row
cutoff_ep = max_ep - days_back * 86400
print(f"DB has {total_cnt} 1Hz samples; exporting last {days_back} days (>= {cutoff_ep})...")

# Export raw 1Hz stream to CSV for Golden Replay tests
cur.execute("""
    SELECT epochSec, hrBpm, rrCsv, motionG, skinTempC, spo2Pct,
           coarseSleepState, opticalSaturated, stepCadence, activityClass, signalQualityLogVar
    FROM biometric_samples
    WHERE epochSec >= ?
    ORDER BY epochSec ASC
""", (cutoff_ep,))

samples_path = os.path.join(out_dir, "real_1hz_window.csv")
exported = 0
with open(samples_path, "w", newline="") as f:
    w = csv.writer(f)
    w.writerow([
        "epochSec", "hrBpm", "rrCsv", "motionG", "skinTempC", "spo2Pct",
        "coarseSleepState", "opticalSaturated", "stepCadence", "activityClass", "signalQualityLogVar"
    ])
    for r in cur:
        w.writerow(["" if v is None else v for v in r])
        exported += 1

# Also export recent daily summaries for A/B comparison reference
cur.execute("""
    SELECT dateIso, sourceKind, recoveryStatus, recoveryPct, hrvRmssdMs, rhrBpm,
           sleepTotalMin, deepMin, remMin, lightMin, awakeMin, sleepEfficiencyPct,
           sleepPerformancePct, strainScore, stressScore0To3, sleepStageConfidence
    FROM daily_summaries
    WHERE isDemo = 0
    ORDER BY dateIso DESC
    LIMIT 30
""")
summaries_path = os.path.join(out_dir, "real_summaries_ref.csv")
sum_rows = cur.fetchall()
with open(summaries_path, "w", newline="") as f:
    w = csv.writer(f)
    w.writerow([
        "dateIso", "sourceKind", "recoveryStatus", "recoveryPct", "hrvRmssdMs", "rhrBpm",
        "sleepTotalMin", "deepMin", "remMin", "lightMin", "awakeMin", "sleepEfficiencyPct",
        "sleepPerformancePct", "strainScore", "stressScore0To3", "sleepStageConfidence"
    ])
    for r in sum_rows:
        w.writerow(["" if v is None else v for v in r])

print(f"Exported {exported} 1Hz samples -> {samples_path}")
print(f"Exported {len(sum_rows)} reference summaries -> {summaries_path}")
print("Run: ./gradlew :app:testDebugUnitTest --tests '*RealDeviceGoldenReplayTest*' --info")
PYEOF
