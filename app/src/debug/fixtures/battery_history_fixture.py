#!/usr/bin/env python3
"""Debug-only battery fixture for emulator validation of the Battery Usage screen.

Writes a ~30 hour battery_history.csv (previous boot: a charge, a day of mixed use, a night of
screen-off idle, a second charge and an evening of use) and matching battery_attribution.jsonl
snapshots (hourly cumulative counters with two Android statistics resets) using the uids of
packages installed on the emulator. The data is synthetic and only ever pushed to a debug build:

  python3 battery_history_fixture.py OUT_DIR NOW_MS BOOT_COUNT gms=10144 chrome=10160 ...
  adb push OUT_DIR/* /data/local/tmp/ && adb shell run-as io.github.kernelpilot.debug \
      sh -c 'cat /data/local/tmp/battery_history.csv > files/battery_history.csv; \
             cat /data/local/tmp/battery_attribution.jsonl > files/battery_attribution.jsonl'
"""
import json
import random
import sys

out, now, boot = sys.argv[1], int(sys.argv[2]), int(sys.argv[3])
uid = dict(a.split("=") for a in sys.argv[4:])
uid = {k: int(v) for k, v in uid.items()}
random.seed(7)
MIN = 60_000
H = 60 * MIN
prev_boot = boot - 1
start = now - 30 * H
end = now - 60 * MIN  # the fixture's boot "ends" an hour ago: a gap before the real samples

# (minutes from start, kind) schedule: charge, day, night, charge, evening.
def state_at(m):
    if m < 120: return "charge"
    if m < 600: return "day"
    if m < 1080: return "night"
    if m < 1200: return "charge"
    return "evening"

def screen_on(m, kind):
    if kind == "night": return m % 240 < 4      # brief notification checks
    if kind == "charge": return m % 60 < 3
    cycle = m % 75
    return cycle < (30 if kind == "day" else 40)

level = 55.0
rows, last = [], None
uptime = 0.0
elapsed0 = 3 * H
cum = {"on": 0, "off": 0, "off_awake": 0}
for m in range(0, (end - start) // MIN):
    kind = state_at(m)
    on = screen_on(m, kind)
    powered = kind == "charge"
    if powered: level = min(100.0, level + 0.42)
    else: level = max(1.0, level - (0.13 if on else (0.009 if kind == "night" else 0.02)))
    awake = 1.0 if on else (0.07 if kind == "night" else 0.18)
    uptime += awake * MIN
    lv = int(level)
    sample = dict(wall=start + m * MIN, elapsed=elapsed0 + m * MIN, uptime=int(uptime), level=lv, on=on, powered=powered)
    if last is None or lv != last["level"] or on != last["on"] or powered != last["powered"] or sample["elapsed"] - last["elapsed"] >= 15 * MIN:
        charge = int(lv * 40_000 + random.randint(-2000, 2000)) if lv > 0 else 0
        volt = int(3600 + lv * 7.5)
        current = (1800 if powered else -(420 if on else 35)) + random.randint(-30, 30)
        flags = (1 if on else 0) | (2 if powered else 0) | (4 if powered and lv < 100 else 0) | (8 if last is None else 0)
        rows.append(f"1,{sample['wall']},{sample['elapsed']},{sample['uptime']},{prev_boot},{lv * 10},{flags},{charge},{current},{volt},{310 + random.randint(-15, 25)}")
        last = sample

with open(f"{out}/battery_history.csv", "w") as f:
    f.write("\n".join(rows) + "\n")

# Hourly cumulative snapshots. Android resets its statistics when unplugged after a full charge.
apps = {
    "chrome": dict(fg=0.55, mah_on=95, wake=[]),
    "youtube": dict(fg=0.25, mah_on=70, wake=[]),
    "maps": dict(fg=0.12, mah_on=60, gnss=True, wake=[("GCoreFlp", 0.4)]),
    "gms": dict(fg=0, mah_on=8, mah_off=9, wake=[("*alarm*", 0.9), ("NlpWakeLock", 1.4), ("GOOGLE_C2DM", 0.6)]),
    "messaging": dict(fg=0.04, mah_on=6, mah_off=2.5, wake=[("bugle_datamodel_executor_wakelock", 0.8)]),
    "photos": dict(fg=0.04, mah_on=9, mah_off=4, wake=[("*job*/com.google.android.apps.photos/.backup.BackupJobService", 1.6)]),
}
system = {"1000": dict(mah=3.5, wake=[("*alarm*", 1.1), ("NetworkStats", 0.3)]), "0": dict(mah=1.2, wake=[])}
snaps, totals = [], None
reset_at = None
for hour in range(0, 29):
    t = start + hour * H
    m0 = hour * 60
    kind = state_at(m0)
    if kind != "charge" and (totals is None or state_at(m0 - 60) == "charge"):
        totals = {"uids": {}, "wake": {}, "kernel": {}, "reasons": {}, "comp": {}, "apps": {}, "on_batt": 0, "off": 0, "off_up": 0}
        reset_at = t
    if totals is None or t > end:
        continue
    if kind != "charge":
        on_minutes = sum(1 for m in range(m0 - 60, m0) if screen_on(m, state_at(m)))
        off_minutes = 60 - on_minutes
        totals["on_batt"] += H
        totals["off"] += off_minutes * MIN
        totals["off_up"] += int(off_minutes * MIN * (0.07 if kind == "night" else 0.18))
        for name, a in apps.items():
            u = totals["uids"].setdefault(uid[name], dict(uid=uid[name], mah=0.0, fgMs=0, bgMs=0, cpuMs=0, wakeMs=0, wakeCount=0, components={}))
            on_share = on_minutes / 60 * (a["fg"] if a["fg"] else 0.02)
            mah = a["mah_on"] * on_share + a.get("mah_off", 0) * off_minutes / 60
            u["mah"] += mah
            u["fgMs"] += int(on_share * H)
            u["bgMs"] += int(off_minutes * MIN * 0.05)
            u["cpuMs"] += int(mah * 9_000)
            comps = u["components"]
            comps["CPU"] = comps.get("CPU", 0) + mah * 0.35
            comps["Screen"] = comps.get("Screen", 0) + mah * 0.45 * (1 if on_minutes else 0)
            comps["GNSS" if a.get("gnss") else "Wi-Fi"] = comps.get("GNSS" if a.get("gnss") else "Wi-Fi", 0) + mah * 0.2
            for wl, per_hour_min in a["wake"]:
                held = int(per_hour_min * MIN * (1.6 if kind == "night" else 1.0))
                key = f"{uid[name]}|{wl}"
                w = totals["wake"].setdefault(key, [uid[name], wl, 0, 0])
                w[2] += held; w[3] += 6
                u["wakeMs"] += held; u["wakeCount"] += 6
                comps["Wake locks"] = comps.get("Wake locks", 0) + held / H * 12
        for name, s in system.items():
            u = totals["uids"].setdefault(int(name), dict(uid=int(name), mah=0.0, cpuMs=0, wakeMs=0, wakeCount=0, components={}))
            u["mah"] += s["mah"]; u["cpuMs"] += int(s["mah"] * 12_000)
            u["components"]["CPU"] = u["components"].get("CPU", 0) + s["mah"]
            for wl, per_hour_min in s["wake"]:
                w = totals["wake"].setdefault(f"{name}|{wl}", [int(name), wl, 0, 0])
                held = int(per_hour_min * MIN); w[2] += held; w[3] += 9
                u["wakeMs"] += held; u["wakeCount"] += 9
        for k, ms, n in [("PowerManagerService.WakeLocks", 4.2, 40), ("qcom_rx_wakelock", 1.3, 22), ("ipa_ws", 0.6, 15), ("alarmtimer", 0.2, 9)]:
            e = totals["kernel"].setdefault(k, [-1, k, 0, 0]); e[2] += int(ms * MIN); e[3] += n
        for k, ms, n in [("200:qcom,smd-modem", 0.9, 30), ("Abort:Pending Wakeup Sources: ipa_ws", 0.1, 4), ("57:qcom,smp2p", 0.4, 12)]:
            e = totals["reasons"].setdefault(k, [-1, k, 0, 0]); e[2] += int(ms * MIN); e[3] += n
        for c, v, a in [("Screen", 120 * on_minutes / 60, 0.9), ("CPU", 30 + 10 * on_minutes / 60, 0.8), ("Wi-Fi", 6, 0.7),
                        ("Mobile radio", 14 if kind != "night" else 5, 0.6), ("GNSS", 4 if kind == "day" else 0.5, 1.0), ("Idle", 2.5, 0.0)]:
            totals["comp"][c] = totals["comp"].get(c, 0) + v
            totals["apps"][c] = totals["apps"].get(c, 0) + v * a
    snaps.append(dict(
        wall=t, elapsed=elapsed0 + hour * H, boot=prev_boot, statsStart=reset_at, onBatteryMs=totals["on_batt"],
        uids=list(json.loads(json.dumps(totals["uids"])).values()),
        components=dict(totals["comp"]), appComponents=dict(totals["apps"]),
        wakeLocks=[dict(uid=w[0], name=w[1], ms=w[2], count=w[3]) for w in totals["wake"].values()],
        kernelWakeLocks=[dict(uid=-1, name=w[1], ms=w[2], count=w[3]) for w in totals["kernel"].values()],
        wakeupReasons=[dict(uid=-1, name=w[1], ms=w[2], count=w[3]) for w in totals["reasons"].values()],
        screenOffMs=totals["off"], screenOffUptimeMs=totals["off_up"],
    ))

with open(f"{out}/battery_attribution.jsonl", "w") as f:
    f.write("\n".join(json.dumps(s) for s in snaps) + "\n")
print(f"{len(rows)} history points, {len(snaps)} snapshots")
