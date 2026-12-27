#!/usr/bin/env python3
"""
Multi-cohort streaming RR + 30s PSG extractor for TAKT Pure-RR SleepNN v2.
Adds 3 diverse open-access clinical + healthy-young cohorts to our existing 150 HMC nights:
  1. MIT-BIH SLPDB (USA, 18 nights): pre-annotated ECG R-peaks + .st sleep stages (~3s total)
  2. UCDDB (Ireland, 25 nights): ~30 MB .rec EDF + _stage.txt (~1 min total)
  3. CAP Sleep Database (Italy, 67 young/healthy nights: n1..n16 healthy controls + nfle1..40 + ins1..9 + brux1..2)
     Streamed 3-at-a-time with immediate .edf deletion in `finally:` so peak temp disk stays small.
"""
import concurrent.futures
import datetime
import os
import re
import time
import urllib.request

import edfio
import numpy as np
import sleepecg
import wfdb

ROOT = os.path.dirname(os.path.abspath(__file__))
OUT_DIR = os.path.join(ROOT, "data", "multi_rr")
TMP_DIR = os.path.join(ROOT, "data", "multi_tmp")
os.makedirs(OUT_DIR, exist_ok=True)
os.makedirs(TMP_DIR, exist_ok=True)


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


def save_npz(out_path: str, beat_times: np.ndarray, onsets: np.ndarray, stages: np.ndarray, lo: float, ln: float, cohort: str):
    tmp = out_path + ".tmp.npz"
    np.savez_compressed(
        tmp,
        beat_times=beat_times.astype(np.float64),
        epoch_onsets=onsets.astype(np.float64),
        stages=stages.astype(np.int8),
        lights_off=np.array(lo, dtype=np.float64),
        lights_on=np.array(ln, dtype=np.float64),
        cohort=np.array(cohort),
    )
    os.replace(tmp, out_path)


# ── 1. MIT-BIH SLPDB (USA, 18 recordings, ~100 KB each) ──
def fetch_slpdb():
    base = "https://physionet.org/files/slpdb/1.0.0"
    with urllib.request.urlopen(f"{base}/", timeout=30) as r:
        html = r.read().decode("utf-8", errors="replace")
    recs = sorted(set(re.findall(r"(slp\d+[a-z]?)\.st", html)))
    st_map = {"W": 0, "1": 1, "2": 1, "3": 2, "4": 2, "R": 3}
    ok = 0
    for rid in recs:
        out_path = os.path.join(OUT_DIR, f"slpdb_{rid}.npz")
        if os.path.exists(out_path) and os.path.getsize(out_path) > 500:
            ok += 1
            continue
        files = []
        try:
            for ext in ("hea", "ecg", "st"):
                p = os.path.join(TMP_DIR, f"{rid}.{ext}")
                download_with_retry(f"{base}/{rid}.{ext}", p)
                files.append(p)
            prefix = os.path.join(TMP_DIR, rid)
            hdr = wfdb.rdheader(prefix)
            fs = float(hdr.fs)
            a_ecg = wfdb.rdann(prefix, "ecg")
            a_st = wfdb.rdann(prefix, "st")
            bt = a_ecg.sample.astype(np.float64) / fs
            onsets, stages = [], []
            for samp, note in zip(a_st.sample, a_st.aux_note):
                tok = note.strip().split()[0] if note and note.strip() else ""
                if tok in st_map:
                    onsets.append(float(samp) / fs)
                    stages.append(st_map[tok])
            if len(stages) >= 120 and len(bt) >= 500:
                on_arr = np.array(onsets, dtype=np.float64)
                st_arr = np.array(stages, dtype=np.int8)
                save_npz(out_path, bt, on_arr, st_arr, float(on_arr[0]), float(on_arr[-1] + 30.0), "SLPDB")
                ok += 1
        except Exception as e:
            print(f"  [SLPDB] FAIL {rid}: {e}", flush=True)
        finally:
            for p in files:
                if os.path.exists(p):
                    os.remove(p)
    print(f"[SLPDB] Ready: {ok}/{len(recs)} nights", flush=True)


# ── 2. UCDDB (Ireland, 25 nights, ~30 MB EDF each) ──
UCD_STAGE_MAP = {0: 0, 1: 3, 2: 1, 3: 1, 4: 2, 5: 2}  # verified from physionet.org/content/ucddb/1.0.0/


def process_ucddb_one(rid: str) -> str:
    out_path = os.path.join(OUT_DIR, f"{rid}.npz")
    if os.path.exists(out_path) and os.path.getsize(out_path) > 500:
        return f"SKIP {rid}"
    base = "https://physionet.org/files/ucddb/1.0.0"
    rec_path = os.path.join(TMP_DIR, f"{rid}.edf")
    st_path = os.path.join(TMP_DIR, f"{rid}_stage.txt")
    try:
        download_with_retry(f"{base}/{rid}_stage.txt", st_path)
        raw_st = []
        with open(st_path) as f:
            for line in f:
                s = line.strip()
                if s.isdigit():
                    raw_st.append(int(s))
        if len(raw_st) < 120:
            return f"SHORT {rid}"
        onsets = np.arange(len(raw_st), dtype=np.float64) * 30.0
        stages = np.array([UCD_STAGE_MAP.get(v, -1) for v in raw_st], dtype=np.int8)

        download_with_retry(f"{base}/{rid}.rec", rec_path)
        edf = edfio.read_edf(rec_path)
        ecg_cands = [s for s in edf.signals if "ecg" in s.label.lower() or "ekg" in s.label.lower()]
        if not ecg_cands:
            return f"NO_ECG {rid}"
        ecg_sig = ecg_cands[0]
        fs = float(ecg_sig.sampling_frequency)
        beats_idx = sleepecg.detect_heartbeats(ecg_sig.data.astype(np.float64), fs=fs)
        bt = beats_idx.astype(np.float64) / fs
        if len(bt) < 500:
            return f"LOW_BEATS {rid}"
        save_npz(out_path, bt, onsets, stages, 0.0, float(onsets[-1] + 30.0), "UCDDB")
        return f"OK {rid} (epochs={len(stages)} beats={len(bt)})"
    except Exception as e:
        return f"FAIL {rid}: {type(e).__name__}: {e}"
    finally:
        for p in (rec_path, st_path):
            if os.path.exists(p):
                os.remove(p)


def fetch_ucddb():
    base = "https://physionet.org/files/ucddb/1.0.0"
    with urllib.request.urlopen(f"{base}/", timeout=30) as r:
        html = r.read().decode("utf-8", errors="replace")
    rids = sorted(set(re.findall(r"(ucddb\d+)\.rec", html)))
    ok = 0
    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as ex:
        for res in ex.map(process_ucddb_one, rids):
            if res.startswith(("OK", "SKIP")):
                ok += 1
            else:
                print(f"  [UCDDB] {res}", flush=True)
    print(f"[UCDDB] Ready: {ok}/{len(rids)} nights", flush=True)


# ── 3. CAP Sleep Database (Italy, young & healthy focus: n1..n16 + nfle1..40 + ins1..9 + brux1..2) ──
CAP_STAGE_MAP = {
    "SLEEP-S0": 0,
    "SLEEP-S1": 1,
    "SLEEP-S2": 1,
    "SLEEP-S3": 2,
    "SLEEP-S4": 2,
    "SLEEP-REM": 3,
}


def parse_hms(s: str) -> float | None:
    s = s.strip().replace(".", ":")
    parts = s.split(":")
    if len(parts) != 3:
        return None
    try:
        return int(parts[0]) * 3600.0 + int(parts[1]) * 60.0 + float(parts[2])
    except ValueError:
        return None


def parse_cap_txt(path: str, edf_start_time: datetime.time):
    start_sec = edf_start_time.hour * 3600.0 + edf_start_time.minute * 60.0 + edf_start_time.second
    onsets, stages = [], []
    with open(path, encoding="utf-8", errors="replace") as f:
        in_table = False
        time_col = -1
        evt_col = -1
        for line in f:
            if not in_table:
                if "Sleep Stage" in line and "Event" in line:
                    cols = [c.strip().lower() for c in line.split("\t")]
                    for ci, cname in enumerate(cols):
                        if "time" in cname:
                            time_col = ci
                        if cname == "event":
                            evt_col = ci
                    in_table = True
                continue
            parts = line.split("\t")
            if time_col < 0 or evt_col < 0 or len(parts) <= max(time_col, evt_col):
                continue
            evt = parts[evt_col].strip()
            if evt not in CAP_STAGE_MAP:
                continue
            t_s = parse_hms(parts[time_col])
            if t_s is None:
                continue
            rel = t_s - start_sec
            if rel < -3600.0:
                rel += 86400.0
            if rel < -30.0:
                continue
            onsets.append(max(0.0, rel))
            stages.append(CAP_STAGE_MAP[evt])
    if not onsets:
        return np.array([], dtype=np.float64), np.array([], dtype=np.int8)
    # Deduplicate & sort monotonically
    order = np.argsort(onsets)
    on_arr = np.array(onsets, dtype=np.float64)[order]
    st_arr = np.array(stages, dtype=np.int8)[order]
    return on_arr, st_arr


def process_cap_one(rid: str) -> str:
    out_path = os.path.join(OUT_DIR, f"cap_{rid}.npz")
    if os.path.exists(out_path) and os.path.getsize(out_path) > 500:
        return f"SKIP cap_{rid}"
    base = "https://physionet.org/files/capslpdb/1.0.0"
    edf_path = os.path.join(TMP_DIR, f"cap_{rid}.edf")
    txt_path = os.path.join(TMP_DIR, f"cap_{rid}.txt")
    try:
        download_with_retry(f"{base}/{rid}.txt", txt_path)
        download_with_retry(f"{base}/{rid}.edf", edf_path)
        edf = edfio.read_edf(edf_path)
        onsets, stages = parse_cap_txt(txt_path, edf.starttime)
        if len(stages) < 120:
            return f"SHORT cap_{rid} ({len(stages)})"
        ecg_cands = [s for s in edf.signals if "ecg" in s.label.lower() or "ekg" in s.label.lower()]
        if not ecg_cands:
            return f"NO_ECG cap_{rid}"
        # Prefer differential ECG1-ECG2 if available
        ecg_sig = next((s for s in ecg_cands if "1" in s.label and "2" in s.label), ecg_cands[0])
        fs = float(ecg_sig.sampling_frequency)
        beats_idx = sleepecg.detect_heartbeats(ecg_sig.data.astype(np.float64), fs=fs)
        bt = beats_idx.astype(np.float64) / fs
        if len(bt) < 500:
            return f"LOW_BEATS cap_{rid} ({len(bt)})"
        cohort = "CAP_HEALTHY" if rid.startswith("n") and rid[1:].isdigit() else "CAP_YOUNG"
        save_npz(out_path, bt, onsets, stages, float(onsets[0]), float(onsets[-1] + 30.0), cohort)
        return f"OK cap_{rid} ({cohort}, epochs={len(stages)} beats={len(bt)})"
    except Exception as e:
        return f"FAIL cap_{rid}: {type(e).__name__}: {e}"
    finally:
        for p in (edf_path, txt_path):
            if os.path.exists(p):
                os.remove(p)


def fetch_cap_selected():
    # ALL 16 healthy controls + ALL young (<=35) non-narcolepsy subjects (exact match for 24M profile; drops elderly ins1..9!)
    rids = [
        # Healthy controls (n1..n16)
        "n1", "n2", "n3", "n4", "n5", "n6", "n7", "n8", "n9", "n10", "n11", "n12", "n13", "n14", "n15", "n16",
        # Young males (<=35) from brux + nfle
        "brux1", "brux2",
        "nfle3", "nfle4", "nfle7", "nfle8", "nfle10", "nfle11", "nfle14",
        "nfle17", "nfle18", "nfle19", "nfle21", "nfle23", "nfle31", "nfle34", "nfle37", "nfle38", "nfle39",
        # Young females (<=35) from nfle (for broader young healthy sleep physiology without elderly bias)
        "nfle1", "nfle5", "nfle6", "nfle9", "nfle15", "nfle16", "nfle20", "nfle27", "nfle28", "nfle30", "nfle32", "nfle33", "nfle36",
    ]
    print(f"[CAP] Streaming {len(rids)} healthy & young (<=35) Italian PSG nights (3 workers, auto-cleanup)...", flush=True)
    t0 = time.time()
    ok, fail = 0, 0
    with concurrent.futures.ThreadPoolExecutor(max_workers=3) as ex:
        for idx, res in enumerate(ex.map(process_cap_one, rids), 1):
            if res.startswith(("OK", "SKIP")):
                ok += 1
            else:
                fail += 1
                print(f"  [CAP {idx}/{len(rids)}] {res}", flush=True)
            if idx % 10 == 0 or idx == len(rids):
                print(f"[CAP] Progress {idx}/{len(rids)} | ok={ok} fail={fail} | {time.time()-t0:.0f}s ({res})", flush=True)


def main():
    fetch_slpdb()
    fetch_ucddb()
    fetch_cap_selected()


if __name__ == "__main__":
    main()
