#!/usr/bin/env python3
"""
Streaming extractor for Haaglanden Medisch Centrum (HMC) Sleep Staging Database (151 PSG nights).
Downloads one EDF at a time (4 parallel workers), extracts ONLY:
  - ECG R-peak beat times (sec) & RR intervals (ms) via SleepECG detector
  - 30-second gold-standard PSG 4-class labels (0=Wake, 1=Light(N1+N2), 2=Deep(N3), 3=REM)
  - Lights off / Lights on window
Immediately deletes each ~100 MB raw .edf in `finally:` so peak temp disk stays < 500 MB
and the entire 151-night clean RR dataset takes ~8 MB on disk.
"""
import concurrent.futures
import os
import re
import time
import urllib.request

import edfio
import numpy as np
import sleepecg

BASE = "https://physionet.org/files/hmc-sleep-staging/1.1/recordings"
ROOT = os.path.dirname(os.path.abspath(__file__))
OUT_DIR = os.path.join(ROOT, "data", "hmc_rr")
TMP_DIR = os.path.join(ROOT, "data", "hmc_tmp")
os.makedirs(OUT_DIR, exist_ok=True)
os.makedirs(TMP_DIR, exist_ok=True)

STAGE_MAP = {
    "Sleep stage W": 0,
    "Sleep stage N1": 1,
    "Sleep stage N2": 1,
    "Sleep stage N3": 2,
    "Sleep stage R": 3,
}


def download_with_retry(url: str, dest: str, retries: int = 4):
    tmp = dest + ".part"
    for attempt in range(retries):
        try:
            urllib.request.urlretrieve(url, tmp)
            os.replace(tmp, dest)
            return
        except Exception:
            if os.path.exists(tmp):
                os.remove(tmp)
            if attempt == retries - 1:
                raise
            time.sleep(2 * (attempt + 1))


def parse_scoring_txt(path: str):
    """Parse HMC _sleepscoring.txt -> (epochs_onset_sec, stages_4class, lights_off_sec, lights_on_sec)."""
    onsets = []
    stages = []
    lights_off = None
    lights_on = None
    with open(path, encoding="utf-8", errors="replace") as f:
        header = next(f, "")
        for line in f:
            parts = [p.strip() for p in line.split(",")]
            if len(parts) < 5:
                continue
            try:
                onset = float(parts[2])
            except ValueError:
                continue
            ann = parts[4]
            if ann == "Lights off" and lights_off is None:
                lights_off = onset
            elif ann == "Lights on":
                lights_on = onset
            elif ann in STAGE_MAP:
                onsets.append(onset)
                stages.append(STAGE_MAP[ann])
    if not onsets:
        return np.array([], dtype=np.float64), np.array([], dtype=np.int8), 0.0, 0.0
    onsets_arr = np.array(onsets, dtype=np.float64)
    stages_arr = np.array(stages, dtype=np.int8)
    lo = float(lights_off) if lights_off is not None else float(onsets_arr[0])
    ln = float(lights_on) if lights_on is not None else float(onsets_arr[-1] + 30.0)
    return onsets_arr, stages_arr, lo, ln


def process_one(sid: str) -> str:
    out_path = os.path.join(OUT_DIR, f"{sid}.npz")
    if os.path.exists(out_path) and os.path.getsize(out_path) > 500:
        return f"SKIP {sid}"

    edf_path = os.path.join(TMP_DIR, f"{sid}.edf")
    txt_path = os.path.join(TMP_DIR, f"{sid}_sleepscoring.txt")
    try:
        download_with_retry(f"{BASE}/{sid}_sleepscoring.txt", txt_path)
        onsets, stages, lo, ln = parse_scoring_txt(txt_path)
        if len(stages) < 120:
            return f"SKIP_SHORT {sid} ({len(stages)} epochs)"

        download_with_retry(f"{BASE}/{sid}.edf", edf_path)
        edf = edfio.read_edf(edf_path)
        ecg_candidates = [s for s in edf.signals if "ecg" in s.label.lower() or "ekg" in s.label.lower()]
        if not ecg_candidates:
            return f"NO_ECG {sid}"
        ecg_sig = ecg_candidates[0]
        fs = float(ecg_sig.sampling_frequency)
        ecg = ecg_sig.data.astype(np.float64)
        beats_idx = sleepecg.detect_heartbeats(ecg, fs=fs)
        beat_times = beats_idx.astype(np.float64) / fs
        if len(beat_times) < 500:
            return f"LOW_BEATS {sid} ({len(beat_times)})"

        tmp_npz = out_path + ".tmp.npz"
        np.savez_compressed(
            tmp_npz,
            beat_times=beat_times,
            epoch_onsets=onsets,
            stages=stages,
            lights_off=np.array(lo, dtype=np.float64),
            lights_on=np.array(ln, dtype=np.float64),
            fs=np.array(fs, dtype=np.float32),
        )
        os.replace(tmp_npz, out_path)
        return f"OK   {sid}: epochs={len(stages)} beats={len(beat_times)}"
    except Exception as e:
        return f"FAIL {sid}: {type(e).__name__}: {e}"
    finally:
        for p in (edf_path, txt_path):
            if os.path.exists(p):
                try:
                    os.remove(p)
                except OSError:
                    pass


def main():
    with urllib.request.urlopen(f"{BASE}/", timeout=30) as r:
        html = r.read().decode("utf-8", errors="replace")
    sids = sorted(set(re.findall(r"(SN\d+)\.edf", html)))
    print(f"Found {len(sids)} HMC clinical PSG nights. Streaming ECG->RR extraction (4 workers)...", flush=True)
    t0 = time.time()
    ok, skip, fail = 0, 0, 0
    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as ex:
        for idx, res in enumerate(ex.map(process_one, sids), 1):
            if res.startswith("OK"):
                ok += 1
            elif res.startswith("SKIP"):
                skip += 1
            else:
                fail += 1
                print(f"  [{idx}/{len(sids)}] {res}", flush=True)
            if idx % 15 == 0 or idx == len(sids):
                elapsed = time.time() - t0
                print(f"Progress {idx}/{len(sids)} | ok={ok} skip={skip} fail={fail} | {elapsed:.0f}s ({res})", flush=True)


if __name__ == "__main__":
    main()
