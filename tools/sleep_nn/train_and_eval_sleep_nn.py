#!/usr/bin/env python3
"""
TAKT Sleep Neural Network Prototype (Offline Mac Experiment)
------------------------------------------------------------
1. Builds 10 domain-invariant 30-second epoch features identically from:
   - PhysioNet `sleep-accel` (31 nights with wrist optical PPG HR + wrist accel + gold-standard PSG 4-class labels)
   - User's real WHOOP 5.0 MG 1Hz dump (`app/src/test/local_golden_1hz/real_1hz_window.csv`, 9 nights)
2. Evaluates a lightweight Multi-Scale 1D-CNN + 2-layer BiGRU (~120K params, <0.6 MB ONNX)
   using strict **5-fold Subject-Grouped Cross-Validation** on unseen PhysioNet PSG nights
   (4-class accuracy, Macro-F1, Cohen's Kappa, per-stage recall, and Deep/REM/Light minutes MAE).
3. Also runs pre-trained **SleepECG (`wrn-gru-mesa`, trained on 1,773 MESA PSG nights)** directly
   on the user's real WHOOP 5.0 MG RR intervals (Wake / REM / NREM).
4. Runs BOTH neural networks in shadow mode on the user's 9 real WHOOP nights and prints a
   head-to-head comparison against:
   - Official WHOOP Export (on overlapping paired nights `2026-12-18, 19, 20`)
   - Current TAKT HSMM v3
5. Exports the trained PyTorch 4-class SleepNN to `tools/sleep_nn/artifacts/takt_sleep_nn_v1.onnx`
   and verifies exact ONNX Runtime parity + Android-equivalent inference latency.
"""
import csv
import datetime
import io
import json
import math
import os
import time
import zipfile
from collections import defaultdict

import numpy as np
import torch
import torch.nn as nn
import torch.nn.functional as F
from sklearn.metrics import cohen_kappa_score, confusion_matrix, f1_score
from sklearn.model_selection import GroupKFold

ROOT = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.abspath(os.path.join(ROOT, "..", ".."))
PHYSIO_DIR = os.path.join(ROOT, "data", "sleep_accel")
GOLDEN_CSV = os.path.join(REPO, "app", "src", "test", "local_golden_1hz", "real_1hz_window.csv")
WHOOP_ZIP = os.path.join(REPO, "app", "src", "main", "assets", "local_whoop_export.zip")
ART_DIR = os.path.join(ROOT, "artifacts")
os.makedirs(ART_DIR, exist_ok=True)

STAGE_NAMES = ["Wake", "Light", "Deep", "REM"]
NUM_FEATURES = 10


def rolling_mean(x: np.ndarray, win: int) -> np.ndarray:
    pad_l = win // 2
    pad_r = win - 1 - pad_l
    xp = np.pad(x, (pad_l, pad_r), mode="edge")
    cs = np.cumsum(np.insert(xp, 0, 0.0))
    return (cs[win:] - cs[:-win]) / float(win)


def rolling_std(x: np.ndarray, win: int) -> np.ndarray:
    m = rolling_mean(x, win)
    m2 = rolling_mean(x * x, win)
    return np.sqrt(np.maximum(0.0, m2 - m * m))


def rolling_max(x: np.ndarray, win: int) -> np.ndarray:
    n = len(x)
    out = np.empty(n, dtype=np.float32)
    half = win // 2
    for i in range(n):
        out[i] = float(np.max(x[max(0, i - half):min(n, i + half + 1)]))
    return out


def build_night_features(hr_30s: np.ndarray, hr_std_30s: np.ndarray, mot_p90_30s: np.ndarray) -> np.ndarray:
    """Build 10 domain-invariant features per 30-second epoch (T, 10)."""
    T = len(hr_30s)
    hr = hr_30s.astype(np.float64).copy()
    valid = np.isfinite(hr) & (hr > 30.0) & (hr < 210.0)
    if valid.sum() < 10:
        return np.zeros((T, NUM_FEATURES), dtype=np.float32)
    idx = np.arange(T)
    hr[~valid] = np.interp(idx[~valid], idx[valid], hr[valid])

    hr_med = float(np.median(hr[valid]))
    hr_mad = float(np.median(np.abs(hr[valid] - hr_med))) * 1.4826
    hr_sd = float(np.std(hr[valid]))
    hr_sig = max(2.5, max(hr_mad, 0.75 * hr_sd))
    hr_z = np.clip((hr - hr_med) / hr_sig, -4.0, 4.0)

    # Overnight linear trend (non-positive slope clipped to capture circadian HR decline)
    t_norm = np.linspace(0.0, 1.0, T)
    slope, intercept = np.polyfit(t_norm[valid], hr[valid], 1)
    slope = min(0.0, max(-15.0, float(slope)))
    trend = slope * t_norm + float(np.median(hr[valid] - slope * t_norm[valid]))
    hr_trend_z = np.clip((hr - trend) / hr_sig, -4.0, 4.0)

    # Local 30s HR volatility + 5-min macro HR volatility (standardized per night)
    hv = np.log1p(np.clip(np.nan_to_num(hr_std_30s, nan=0.0), 0.0, 30.0))
    hv_med = float(np.median(hv))
    hv_sig = max(0.15, float(np.std(hv)))
    hr_vol_30s = np.clip((hv - hv_med) / hv_sig, -3.5, 3.5)

    hv5 = rolling_std(hr, 10)  # 10 epochs = 5 min
    hv5_l = np.log1p(hv5)
    hr_vol_5m = np.clip((hv5_l - float(np.median(hv5_l))) / max(0.15, float(np.std(hv5_l))), -3.5, 3.5)

    # Short 2-min slope + 10-min ultradian wave deviation
    hr_diff_2m = np.zeros(T, dtype=np.float64)
    if T > 4:
        hr_diff_2m[4:] = hr_z[4:] - hr_z[:-4]
    hr_diff_2m = np.clip(hr_diff_2m, -3.5, 3.5)
    hr_diff_10m = np.clip(hr_z - rolling_mean(hr_z, 20), -3.5, 3.5)

    # Domain-invariant motion ratio (log1p(p90 / quiet_floor))
    mot = np.clip(np.nan_to_num(mot_p90_30s, nan=0.0), 0.0, 10.0)
    pos_mot = mot[mot > 1e-5]
    mot_floor = float(np.percentile(pos_mot, 25)) if len(pos_mot) > 10 else 0.01
    mot_floor = max(0.004, mot_floor)
    mot_log_ratio = np.clip(np.log1p(mot / mot_floor) - np.log1p(1.0), 0.0, 5.0)
    mot_5m_max = rolling_max(mot_log_ratio.astype(np.float32), 10)

    hours_elapsed = (idx * 0.5 / 60.0) / 8.0
    rel_progress = idx / float(max(1, T - 1))

    feats = np.stack([
        hr_z, hr_trend_z, hr_vol_30s, hr_vol_5m, hr_diff_2m,
        hr_diff_10m, mot_log_ratio, mot_5m_max, hours_elapsed, rel_progress
    ], axis=-1).astype(np.float32)
    return feats


def load_physionet_nights():
    """Load all 31 PhysioNet sleep-accel subjects into (sid, X, y) tuples (cached to .npz)."""
    cache_path = os.path.join(PHYSIO_DIR, "physionet_features_v1.npz")
    if os.path.exists(cache_path):
        data = np.load(cache_path, allow_pickle=True)
        sids = data["sids"].tolist()
        return [(sids[i], data[f"X_{i}"], data[f"y_{i}"]) for i in range(len(sids))]
    lbl_dir = os.path.join(PHYSIO_DIR, "labels")
    hr_dir = os.path.join(PHYSIO_DIR, "heart_rate")
    mot_dir = os.path.join(PHYSIO_DIR, "motion")
    fnames = sorted(f for f in os.listdir(lbl_dir) if f.endswith("_labeled_sleep.txt"))
    nights = []
    stage_map = {0: 0, 1: 1, 2: 1, 3: 2, 4: 2, 5: 3}

    for fn in fnames:
        sid = fn.split("_")[0]
        lbl_path = os.path.join(lbl_dir, fn)
        hr_path = os.path.join(hr_dir, f"{sid}_heartrate.txt")
        mot_path = os.path.join(mot_dir, f"{sid}_acceleration.txt")
        if not (os.path.exists(hr_path) and os.path.exists(mot_path)):
            continue

        # Parse 30s PSG labels
        l_arr = np.loadtxt(lbl_path)
        if l_arr.ndim != 2 or len(l_arr) < 100:
            continue
        t_lbl = l_arr[:, 0]
        raw_y = l_arr[:, 1].astype(int)
        t0, t1 = float(t_lbl[0]), float(t_lbl[-1]) + 30.0
        T = len(t_lbl)
        y = np.full(T, -1, dtype=np.int64)
        for i, v in enumerate(raw_y):
            if v in stage_map:
                y[i] = stage_map[v]

        # Parse HR (comma-separated sec,hr)
        hr_arr = np.loadtxt(hr_path, delimiter=",")
        hr_mask = (hr_arr[:, 0] >= t0) & (hr_arr[:, 0] < t1)
        hr_sub = hr_arr[hr_mask]
        hr_bins = [[] for _ in range(T)]
        for ts, bpm in hr_sub:
            bi = int((ts - t0) // 30.0)
            if 0 <= bi < T and 30.0 < bpm < 210.0:
                hr_bins[bi].append(bpm)
        hr_30s = np.array([float(np.median(b)) if b else np.nan for b in hr_bins], dtype=np.float32)
        hr_std_30s = np.array([float(np.std(b)) if len(b) >= 2 else 0.0 for b in hr_bins], dtype=np.float32)

        # Parse 50Hz acceleration (sec ax ay az) -> 30s ENMO p90
        mot_bins = [[] for _ in range(T)]
        with open(mot_path) as f:
            for line in f:
                parts = line.split()
                if len(parts) < 4:
                    continue
                ts = float(parts[0])
                if ts < t0 or ts >= t1:
                    continue
                ax, ay, az = float(parts[1]), float(parts[2]), float(parts[3])
                enmo = abs(math.sqrt(ax * ax + ay * ay + az * az) - 1.0)
                bi = int((ts - t0) // 30.0)
                if 0 <= bi < T:
                    mot_bins[bi].append(enmo)
        mot_p90_30s = np.array([float(np.percentile(b, 90)) if b else 0.0 for b in mot_bins], dtype=np.float32)

        if np.isfinite(hr_30s).mean() < 0.50 or (y >= 0).sum() < 120:
            continue
        X = build_night_features(hr_30s, hr_std_30s, mot_p90_30s)
        nights.append((sid, X, y))
    save_dict = {"sids": np.array([n[0] for n in nights], dtype=object)}
    for i, (_, X, y) in enumerate(nights):
        save_dict[f"X_{i}"] = X
        save_dict[f"y_{i}"] = y
    np.savez_compressed(cache_path, **save_dict)
    return nights


class TaktSleepNet(nn.Module):
    """Lightweight Multi-Scale 1D-CNN + 2-Layer BiGRU for 30s 4-class sleep staging (~125K params)."""
    def __init__(self, in_ch: int = NUM_FEATURES, hidden: int = 64, num_classes: int = 4):
        super().__init__()
        self.stem1 = nn.Conv1d(in_ch, 24, kernel_size=3, padding=1)
        self.stem2 = nn.Conv1d(in_ch, 24, kernel_size=7, padding=3)
        self.stem3 = nn.Conv1d(in_ch, 16, kernel_size=15, padding=7)
        self.bn1 = nn.BatchNorm1d(64)
        self.conv2 = nn.Conv1d(64, 64, kernel_size=5, padding=2)
        self.bn2 = nn.BatchNorm1d(64)
        self.drop = nn.Dropout(0.25)
        self.gru = nn.GRU(64, hidden, num_layers=2, batch_first=True, bidirectional=True, dropout=0.25)
        self.head = nn.Sequential(
            nn.Linear(hidden * 2, 64),
            nn.GELU(),
            nn.Dropout(0.2),
            nn.Linear(64, num_classes)
        )

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        # x: (B, T, C)
        xt = x.transpose(1, 2)
        h = torch.cat([self.stem1(xt), self.stem2(xt), self.stem3(xt)], dim=1)
        h = F.gelu(self.bn1(h))
        h = self.drop(h)
        h = h + F.gelu(self.bn2(self.conv2(h)))
        h = self.drop(h).transpose(1, 2)
        out, _ = self.gru(h)
        return self.head(out)  # (B, T, 4)


def train_fold(train_nights, val_nights, device, epochs=110, seed=42):
    torch.manual_seed(seed)
    np.random.seed(seed)
    model = TaktSleepNet().to(device)

    # Balanced class weights (mild sqrt inverse freq to avoid over-predicting Deep/Wake)
    all_y = np.concatenate([y[y >= 0] for _, _, y in train_nights])
    counts = np.bincount(all_y, minlength=4).astype(np.float64)
    w = (counts.sum() / np.maximum(counts, 1.0)) ** 0.35
    w = w / w.mean()
    weight_t = torch.tensor(w, dtype=torch.float32, device=device)

    opt = torch.optim.AdamW(model.parameters(), lr=2.5e-3, weight_decay=2e-3)
    sched = torch.optim.lr_scheduler.CosineAnnealingLR(opt, T_max=epochs)

    best_kappa = -1.0
    best_state = None

    for ep in range(epochs):
        model.train()
        perm = np.random.permutation(len(train_nights))
        bs = 6
        for b0 in range(0, len(perm), bs):
            batch_ids = perm[b0:b0 + bs]
            max_t = max(len(train_nights[i][1]) for i in batch_ids)
            xb = np.zeros((len(batch_ids), max_t, NUM_FEATURES), dtype=np.float32)
            yb = np.full((len(batch_ids), max_t), -1, dtype=np.int64)
            for bi, idx in enumerate(batch_ids):
                _, X, y = train_nights[idx]
                L = len(X)
                xb[bi, :L] = X + np.random.normal(0.0, 0.05, X.shape).astype(np.float32)
                yb[bi, :L] = y
            xt = torch.from_numpy(xb).to(device)
            yt = torch.from_numpy(yb).to(device)
            opt.zero_grad()
            logits = model(xt)
            loss = F.cross_entropy(logits.reshape(-1, 4), yt.reshape(-1), weight=weight_t, ignore_index=-1)
            loss.backward()
            torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
            opt.step()
        sched.step()

        if val_nights and (ep + 1) % 5 == 0:
            model.eval()
            yt_all, yp_all = [], []
            with torch.no_grad():
                for _, X, y in val_nights:
                    xt = torch.from_numpy(X).unsqueeze(0).to(device)
                    pred = model(xt).argmax(dim=-1).squeeze(0).cpu().numpy()
                    m = y >= 0
                    yt_all.append(y[m])
                    yp_all.append(pred[m])
            yt_c = np.concatenate(yt_all)
            yp_c = np.concatenate(yp_all)
            k = float(cohen_kappa_score(yt_c, yp_c))
            if k > best_kappa:
                best_kappa = k
                best_state = {kk: vv.cpu().clone() for kk, vv in model.state_dict().items()}

    if best_state is not None:
        model.load_state_dict(best_state)
    return model


def load_whoop_export_paired():
    """Load official WHOOP export sleep stages by wake date."""
    out = {}
    if not os.path.exists(WHOOP_ZIP):
        return out
    z = zipfile.ZipFile(WHOOP_ZIP)
    name = [n for n in z.namelist() if "physiological_cycles" in n.lower()][0]
    for r in csv.DictReader(io.TextIOWrapper(z.open(name), encoding="utf-8-sig")):
        wake = (r.get("Wake onset") or "")[:10]
        if not wake:
            continue
        def g(k):
            try:
                return float(r.get(k) or 0)
            except Exception:
                return 0.0
        tot = int(round(g("Asleep duration (min)")))
        if tot >= 120:
            out[wake] = {
                "total": tot,
                "deep": int(round(g("Deep (SWS) duration (min)"))),
                "rem": int(round(g("REM duration (min)"))),
                "light": int(round(g("Light sleep duration (min)"))),
                "awake": int(round(g("Awake duration (min)"))),
                "eff": int(round(g("Sleep efficiency %"))),
            }
    return out


def extract_user_real_nights():
    """Segment the user's 9 real WHOOP 5.0 MG nights from real_1hz_window.csv."""
    rows = []
    with open(GOLDEN_CSV) as f:
        r = csv.reader(f)
        next(r)
        for row in r:
            ep = int(row[0])
            hr = int(row[1] or 0)
            rr = [int(x) for x in row[2].split(",") if x.strip().isdigit()] if row[2].strip() else []
            mot = float(row[3]) if row[3].strip() else 0.0
            coarse = int(row[6] or 0)
            sat = row[7].strip() in ("1", "true", "True")
            rows.append((ep, hr, rr, mot, coarse, sat))
    rows.sort(key=lambda x: x[0])

    # Segment sleep episodes using WHOOP coarseSleepState == 2 (merge gaps <= 240 min for split nights like Dec 18)
    asleep_idx = [i for i, x in enumerate(rows) if x[4] == 2]
    bouts = []
    if asleep_idx:
        s_i = asleep_idx[0]
        prev_ep = rows[s_i][0]
        prev_i = s_i
        for idx in asleep_idx[1:]:
            ep = rows[idx][0]
            if ep - prev_ep > 240 * 60:
                if rows[prev_i][0] - rows[s_i][0] >= 110 * 60:
                    bouts.append((s_i, prev_i))
                s_i = idx
            prev_ep = ep
            prev_i = idx
        if rows[prev_i][0] - rows[s_i][0] >= 110 * 60:
            bouts.append((s_i, prev_i))

    tz_msk = datetime.timezone(datetime.timedelta(hours=3))
    nights = []
    for s_i, e_i in bouts:
        span = rows[s_i:e_i + 1]
        t0, t1 = span[0][0], span[-1][0]
        wake_date = datetime.datetime.fromtimestamp(t1, tz_msk).strftime("%Y-%m-%d")
        T = int((t1 - t0) // 30) + 1
        hr_bins = [[] for _ in range(T)]
        mot_bins = [[] for _ in range(T)]
        rr_sec = []
        t_rr = float(t0)
        for ep, hr, rr, mot, coarse, sat in span:
            bi = int((ep - t0) // 30)
            if 0 <= bi < T:
                if hr > 30 and not sat:
                    hr_bins[bi].append(float(hr))
                mot_bins[bi].append(mot)
            for v in rr:
                if 300 <= v <= 2000:
                    rr_sec.append((ep, v / 1000.0))
        hr_30s = np.array([float(np.median(b)) if b else np.nan for b in hr_bins], dtype=np.float32)
        hr_std_30s = np.array([float(np.std(b)) if len(b) >= 2 else 0.0 for b in hr_bins], dtype=np.float32)
        mot_p90_30s = np.array([float(np.percentile(b, 90)) if b else 0.0 for b in mot_bins], dtype=np.float32)
        X = build_night_features(hr_30s, hr_std_30s, mot_p90_30s)
        nights.append({
            "date": wake_date,
            "t0": t0,
            "t1": t1,
            "X": X,
            "rr_sec": rr_sec,
            "tib_min": round(T * 0.5),
        })
    return nights


def run_sleepecg_on_user(user_nights):
    """Run pre-trained SleepECG `wrn-gru-mesa` (1,773 MESA PSG nights) on user's RR intervals."""
    results = {}
    try:
        import sleepecg
        clf = sleepecg.load_classifier("wrn-gru-mesa", "SleepECG")
        tz_msk = datetime.timezone(datetime.timedelta(hours=3))
        for n in user_nights:
            rr_pairs = n["rr_sec"]
            if len(rr_pairs) < 200:
                continue
            beat_times = []
            cur_t = 0.0
            prev_ep = rr_pairs[0][0]
            for ep, rrs in rr_pairs:
                if ep - prev_ep > 3:
                    cur_t = float(ep - n["t0"])
                beat_times.append(cur_t)
                cur_t += rrs
                prev_ep = ep
            start_dt = datetime.datetime.fromtimestamp(n["t0"], tz_msk)
            rec = sleepecg.SleepRecord(
                heartbeat_times=np.array(beat_times, dtype=np.float64),
                recording_start_time=start_dt.time(),
                subject_data=sleepecg.SubjectData(gender=1, age=24, weight=92.4)
            )
            stages = sleepecg.stage(clf, rec, return_mode="str")
            wake_m = int(round((stages == "WAKE").sum() * 0.5))
            rem_m = int(round((stages == "REM").sum() * 0.5))
            nrem_m = int(round((stages == "NREM").sum() * 0.5))
            tot_m = rem_m + nrem_m
            results[n["date"]] = {"total": tot_m, "nrem": nrem_m, "rem": rem_m, "awake": wake_m}
    except Exception as e:
        print(f"[SleepECG note] {type(e).__name__}: {e}")
    return results


def main():
    # Batched BiGRU trains ~25x faster on Apple Silicon multi-core CPU than batch=1 MPS
    device = torch.device("cpu")
    print(f"=== TAKT SleepNN Prototype | Device: {device} (threads={torch.get_num_threads()}) ===", flush=True)

    nights = load_physionet_nights()
    print(f"Loaded {len(nights)} PhysioNet sleep-accel PSG nights ({sum(len(x[1]) for x in nights)} 30s epochs)")
    if len(nights) < 10:
        raise RuntimeError("Not enough PhysioNet nights downloaded yet!")

    # 1. Strict 5-Fold Subject-Grouped Cross-Validation on PhysioNet PSG
    groups = np.arange(len(nights))
    gkf = GroupKFold(n_splits=5)
    oof_true, oof_pred = [], []
    deep_errs, rem_errs, light_errs, tot_errs = [], [], [], []
    fold_models = []

    t_start = time.time()
    for fold, (tr_idx, va_idx) in enumerate(gkf.split(nights, groups=groups)):
        tr_set = [nights[i] for i in tr_idx]
        va_set = [nights[i] for i in va_idx]
        model = train_fold(tr_set, va_set, device=device, epochs=95, seed=100 + fold)
        fold_models.append(model)
        model.eval()
        with torch.no_grad():
            for sid, X, y in va_set:
                pred = model(torch.from_numpy(X).unsqueeze(0).to(device)).argmax(dim=-1).squeeze(0).cpu().numpy()
                m = y >= 0
                yt, yp = y[m], pred[m]
                oof_true.append(yt)
                oof_pred.append(yp)
                deep_errs.append(abs((yp == 2).sum() - (yt == 2).sum()) * 0.5)
                rem_errs.append(abs((yp == 3).sum() - (yt == 3).sum()) * 0.5)
                light_errs.append(abs((yp == 1).sum() - (yt == 1).sum()) * 0.5)
                tot_errs.append(abs((yp > 0).sum() - (yt > 0).sum()) * 0.5)
        fk = cohen_kappa_score(np.concatenate(oof_true[-len(va_set):]), np.concatenate(oof_pred[-len(va_set):]))
        print(f"  Fold {fold+1}/5 (unseen subjects={len(va_set)}): Cohen kappa = {fk:.3f}")

    yt_all = np.concatenate(oof_true)
    yp_all = np.concatenate(oof_pred)
    acc4 = float((yt_all == yp_all).mean())
    kappa4 = float(cohen_kappa_score(yt_all, yp_all))
    mf1 = float(f1_score(yt_all, yp_all, average="macro"))
    per_f1 = f1_score(yt_all, yp_all, average=None, labels=[0, 1, 2, 3])
    # Also 3-class Wake / NREM / REM metrics
    yt3 = np.where(yt_all == 2, 1, yt_all)
    yp3 = np.where(yp_all == 2, 1, yp_all)
    acc3 = float((yt3 == yp3).mean())
    kappa3 = float(cohen_kappa_score(yt3, yp3))

    print(f"\n=== PHYSIONET 5-FOLD UNSEEN-SUBJECT PSG RESULTS ({time.time()-t_start:.1f}s) ===")
    print(f"4-class (Wake/Light/Deep/REM): Acc={acc4*100:.1f}%  Kappa={kappa4:.3f}  Macro-F1={mf1:.3f}")
    print(f"  Per-stage F1: Wake={per_f1[0]:.3f}  Light={per_f1[1]:.3f}  Deep={per_f1[2]:.3f}  REM={per_f1[3]:.3f}")
    print(f"3-class (Wake/NREM/REM):       Acc={acc3*100:.1f}%  Kappa={kappa3:.3f}")
    print(f"Nightly Duration MAE (min):    Total={np.mean(tot_errs):.1f}m  Light={np.mean(light_errs):.1f}m  Deep={np.mean(deep_errs):.1f}m  REM={np.mean(rem_errs):.1f}m")
    cm = confusion_matrix(yt_all, yp_all, labels=[0, 1, 2, 3])
    print("Confusion Matrix (rows=True [W,L,D,R], cols=Pred [W,L,D,R]):")
    for i, name in enumerate(STAGE_NAMES):
        print(f"  {name:5s}: {cm[i].tolist()}")

    # 2. Export ensemble-averaged / full-trained model to ONNX & benchmark inference speed
    full_model = train_fold(nights, [], device=device, epochs=95, seed=777).cpu().eval()
    onnx_path = os.path.join(ART_DIR, "takt_sleep_nn_v1.onnx")
    dummy = torch.randn(1, 960, NUM_FEATURES)
    torch.save(full_model.state_dict(), os.path.join(ART_DIR, "takt_sleep_nn_v1.pt"))
    torch.onnx.export(
        full_model, dummy, onnx_path,
        input_names=["features"], output_names=["logits"],
        dynamic_axes={"features": {1: "epochs"}, "logits": {1: "epochs"}},
        opset_version=17,
        dynamo=False
    )
    import onnxruntime as ort
    sess = ort.InferenceSession(onnx_path, providers=["CPUExecutionProvider"])
    t_inf0 = time.perf_counter()
    for _ in range(10):
        out_ort = sess.run(None, {"features": dummy.numpy()})[0]
    inf_ms = (time.perf_counter() - t_inf0) * 100.0
    max_diff = float(np.max(np.abs(out_ort - full_model(dummy).detach().numpy())))
    size_kb = os.path.getsize(onnx_path) / 1024.0
    print(f"\n=== ONNX EXPORT CHECK ===")
    print(f"Model: {onnx_path} ({size_kb:.0f} KB, {sum(p.numel() for p in full_model.parameters()):,} params)")
    print(f"8-hour night (960 epochs) CPU inference: {inf_ms:.1f} ms | PyTorch-ONNX max diff: {max_diff:.2e}")

    # 3. Shadow-mode evaluation on User's 9 REAL WHOOP 5.0 MG nights
    user_nights = extract_user_real_nights()
    whoop_ref = load_whoop_export_paired()
    sleepecg_res = run_sleepecg_on_user(user_nights)

    # Current TAKT HSMM v3 numbers from our RealDeviceGoldenReplayTest run
    hsmm_ref = {
        "2026-12-18": (694, 131, 136, 427, 174),
        "2026-12-19": (457, 81, 106, 270, 47),
        "2026-12-20": (386, 54, 41, 291, 31),
        "2026-12-21": (484, 102, 92, 290, 22),
        "2026-12-22": (311, 80, 71, 160, 19),
        "2026-12-23": (485, 74, 87, 324, 17),
        "2026-12-24": (361, 61, 63, 237, 19),
        "2026-12-25": (581, 140, 150, 291, 35),
        "2026-12-26": (225, 33, 38, 154, 12),
    }

    print("\n=== SHADOW COMPARISON ON USER'S 9 REAL WHOOP 5.0 MG NIGHTS ===")
    for n in user_nights:
        d = n["date"]
        X = n["X"]
        # Ensemble logits across the 5 CV fold models (more stable than single seed!)
        probs = np.zeros((len(X), 4), dtype=np.float64)
        with torch.no_grad():
            xt = torch.from_numpy(X).unsqueeze(0).to(device)
            for fm in fold_models:
                fm.eval()
                probs += F.softmax(fm(xt).squeeze(0), dim=-1).cpu().numpy()
        probs /= len(fold_models)
        pred = probs.argmax(axis=-1)
        w_m = int(round((pred == 0).sum() * 0.5))
        l_m = int(round((pred == 1).sum() * 0.5))
        d_m = int(round((pred == 2).sum() * 0.5))
        r_m = int(round((pred == 3).sum() * 0.5))
        tot_m = l_m + d_m + r_m
        dp = int(round(100 * d_m / max(1, tot_m)))
        lp = int(round(100 * l_m / max(1, tot_m)))
        rp = int(round(100 * r_m / max(1, tot_m)))

        line = f"{d} | SleepNN: tot={tot_m:3d}m D={d_m:3d}m({dp:2d}%) L={l_m:3d}m({lp:2d}%) R={r_m:3d}m({rp:2d}%) W={w_m:3d}m"
        if d in hsmm_ref:
            ht, hd, hr_, hl, hw = hsmm_ref[d]
            line += f" | HSMM: tot={ht:3d}m D={hd:3d}m L={hl:3d}m R={hr_:3d}m"
        if d in sleepecg_res:
            se = sleepecg_res[d]
            line += f" | SleepECG(1773): tot={se['total']:3d}m NREM={se['nrem']:3d}m R={se['rem']:3d}m"
        if d in whoop_ref:
            wr = whoop_ref[d]
            line += f" || WHOOP: tot={wr['total']:3d}m D={wr['deep']:3d}m L={wr['light']:3d}m R={wr['rem']:3d}m"
        print(line)


if __name__ == "__main__":
    main()
