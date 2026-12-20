#!/usr/bin/env python3
"""Dev-only: post a few synthetic runs to the local workouts API so the Ghost
Picker / race UI can be built against real responses before live metrics exist.
Safe to delete. Run:  python3 seed_workouts.py"""
import json, time, urllib.request, math

BASE = "http://127.0.0.1:8099"
MPH = 0.44704  # mph -> m/s
MI  = 1609.34

def run(days_ago, minutes, avg_mph, incline, wtype="STEADY", profile="even", user="runner_one"):
    """Build 1 Hz checkpoints [elapsed_ms, cum_dist_m, speed_mps, incline_pct]."""
    secs = int(minutes * 60)
    cps, dist = [], 0.0
    for s in range(secs + 1):
        # gentle speed profile around the average
        if profile == "negative":   f = 0.9 + 0.2 * (s / secs)
        elif profile == "intervals":f = 1.0 + 0.35 * math.sin(s / 25.0)
        else:                       f = 1.0 + 0.05 * math.sin(s / 40.0)
        spd = max(0.3, avg_mph * MPH * f)
        dist += spd  # 1 s step
        cps.append([s * 1000, round(dist, 2), round(spd, 3), float(incline)])
    body = {
        "user_id": user,
        "started_at": int(time.time() - days_ago * 86400),
        "duration_sec": secs,
        "avg_incline_pct": incline,
        "workout_type": wtype,
        "split_strategy": "NEGATIVE" if profile == "negative" else ("VARIABLE" if profile=="intervals" else "EVEN"),
        "checkpoints": cps,
    }
    data = json.dumps(body).encode()
    req = urllib.request.Request(BASE + "/api/workouts", data=data,
                                 headers={"Content-Type": "application/json"}, method="POST")
    with urllib.request.urlopen(req, timeout=10) as r:
        print(f"  {minutes:>4} min @ {avg_mph} mph, {profile:<9} ->", r.read().decode())

print("seeding synthetic runs...")
run(days_ago=9,  minutes=22, avg_mph=3.0, incline=1.0, profile="even")        # easy mile+
run(days_ago=5,  minutes=18, avg_mph=3.4, incline=0.5, profile="even")        # faster
run(days_ago=3,  minutes=24, avg_mph=3.1, incline=1.0, profile="even", user="runner_two")   # second runner
run(days_ago=1,  minutes=20, avg_mph=3.6, incline=0.5, profile="negative", user="runner_two") # second runner PR
run(days_ago=2,  minutes=31, avg_mph=3.2, incline=2.0, wtype="INCLINE_WALK", profile="negative")  # long/hills -> likely PR at 5K
run(days_ago=0,  minutes=16, avg_mph=3.8, incline=0.0, wtype="TEMPO", profile="intervals")        # fastest mile -> PR at 1mi
print("done.")
