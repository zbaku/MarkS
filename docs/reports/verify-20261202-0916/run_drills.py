#!/usr/bin/env python3
"""Drive MarkS built-in debug drills on the real device (non-destructive set)."""
import os, subprocess, sys, time

PROJ_EXT = "/proc/1/root/storage/emulated/0/Claude/03-代码项目/MarkS"
AM = ["nsenter", "-t", "1", "-m", "--", "env", "PATH=/system/bin:/system/xbin", "/system/bin/am"]

def sh(args, timeout=60):
    p = subprocess.run(args, capture_output=True, text=True, timeout=timeout)
    return p.returncode, (p.stdout + p.stderr).strip()

def start(action=None, wait=True):
    cmd = AM + ["start", "-W" if wait else "-n", "-n", "com.marks.terminal/.MainActivity"]
    if not wait:
        cmd = AM + ["start", "-n", "com.marks.terminal/.MainActivity"]
    if action:
        cmd += ["--es", "debug_action", action]
    return sh(cmd, timeout=60)

def wait_marker(path, marker, timeout):
    t0 = time.monotonic()
    while time.monotonic() - t0 < timeout:
        try:
            with open(path, "r", errors="replace") as f:
                txt = f.read()
        except FileNotFoundError:
            txt = ""
        if marker in txt:
            return round(time.monotonic() - t0, 1), txt
        time.sleep(0.5)
    try:
        txt = open(path, "r", errors="replace").read()
    except FileNotFoundError:
        txt = "(missing log)"
    return None, txt

def step(name, action, path, marker, timeout):
    print("=" * 70)
    print(f"### {name}: debug_action={action}")
    if os.path.exists(path):
        os.remove(path)
    rc, out = start(action)
    print(f"am_start_rc={rc} {out.splitlines()[:1]}")
    dt, txt = wait_marker(path, marker, timeout)
    if dt is None:
        print(f"[TIMEOUT {timeout}s] marker {marker} not found")
    else:
        print(f"[OK {dt}s] marker {marker}")
    print(txt.strip())
    return txt

results = {}

start()
time.sleep(1.5)

t = step("stage4_drill", "stage4_drill", f"{PROJ_EXT}/.tmp_stage4_drill.log", "STAGE4_DRILL=", 45)
results["stage4"] = "STAGE4_DRILL=PASS" in t
start()
time.sleep(0.8)
t = step("stage4_cleanup", "stage4_cleanup", f"{PROJ_EXT}/.tmp_stage4_drill.log", "STAGE4_CLEANUP=DONE", 25)
results["stage4_cleanup"] = "STAGE4_CLEANUP=DONE" in t

start()
time.sleep(0.8)
t = step("logs_drill", "logs_drill", f"{PROJ_EXT}/.tmp_logs_drill.log", "LOGS_DRILL=", 35)
results["logs"] = "LOGS_DRILL=PASS" in t

t = step("stage3_drill", "stage3_drill", f"{PROJ_EXT}/.tmp_stage3_drill.log", "STAGE3_DRILL=", 45)
results["stage3"] = "STAGE3_DRILL=PASS" in t

print("=" * 70)
print("### force-stop then stage3_verify_reattach")
rc, out = sh(AM + ["force-stop", "com.marks.terminal"], timeout=60)
print(f"force_stop_rc={rc}")
time.sleep(1.2)
t = step("stage3_verify_reattach", "stage3_verify_reattach", f"{PROJ_EXT}/.tmp_stage3_drill.log", "STAGE3_VERIFY=", 35)
results["stage3_verify"] = "STAGE3_VERIFY=PASS" in t

start()
time.sleep(0.8)
t = step("stage3_cleanup", "stage3_cleanup", f"{PROJ_EXT}/.tmp_stage3_drill.log", "STAGE3_CLEANUP=DONE", 25)
results["stage3_cleanup"] = "STAGE3_CLEANUP=DONE" in t

start()
time.sleep(0.8)
t = step("stage6_compat", "stage6_compat", f"{PROJ_EXT}/.tmp_stage6_compat.log", "STAGE6_COMPAT=", 35)
results["stage6"] = "STAGE6_COMPAT=PASS" in t

print("=" * 70)
print("DRILL_SUMMARY: " + ", ".join(f"{k}={'PASS' if v else 'FAIL'}" for k, v in results.items()))
sys.exit(0 if all(results.values()) else 1)
