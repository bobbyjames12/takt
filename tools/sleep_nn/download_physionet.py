#!/usr/bin/env python3
"""Download open-access PhysioNet sleep-accel (Walch et al., 2019):
31 real human nights with wrist optical PPG HR, wrist accelerometer motion,
and 30-second gold-standard PSG sleep stages (Wake/N1/N2/N3/REM).
"""
import concurrent.futures
import os
import re
import urllib.request

BASE = "https://physionet.org/files/sleep-accel/1.0.0"
OUT = os.path.join(os.path.dirname(__file__), "data", "sleep_accel")

def fetch_text(url: str) -> str:
    with urllib.request.urlopen(url, timeout=30) as r:
        return r.read().decode("utf-8", errors="replace")

def download_one(args):
    import time
    subdir, fname = args
    dest_dir = os.path.join(OUT, subdir)
    os.makedirs(dest_dir, exist_ok=True)
    dest = os.path.join(dest_dir, fname)
    if os.path.exists(dest) and os.path.getsize(dest) > 100:
        return f"SKIP {subdir}/{fname}"
    url = f"{BASE}/{subdir}/{fname}"
    tmp = dest + ".tmp"
    for attempt in range(4):
        try:
            urllib.request.urlretrieve(url, tmp)
            os.replace(tmp, dest)
            return f"OK   {subdir}/{fname} ({os.path.getsize(dest)//1024}KB)"
        except Exception as e:
            if os.path.exists(tmp):
                os.remove(tmp)
            if attempt == 3:
                return f"FAIL {subdir}/{fname}: {e}"
            time.sleep(2 * (attempt + 1))

def main():
    html = fetch_text(f"{BASE}/labels/")
    ids = sorted(set(re.findall(r"(\d+)_labeled_sleep\.txt", html)))
    print(f"Found {len(ids)} PSG subjects on PhysioNet sleep-accel")
    tasks = []
    for sid in ids:
        tasks.append(("labels", f"{sid}_labeled_sleep.txt"))
        tasks.append(("heart_rate", f"{sid}_heartrate.txt"))
        tasks.append(("motion", f"{sid}_acceleration.txt"))
    ok = 0
    with concurrent.futures.ThreadPoolExecutor(max_workers=8) as ex:
        for res in ex.map(download_one, tasks):
            ok += 1
            if ok % 15 == 0 or ok == len(tasks):
                print(f"Progress: {ok}/{len(tasks)} ({res})")

if __name__ == "__main__":
    main()
