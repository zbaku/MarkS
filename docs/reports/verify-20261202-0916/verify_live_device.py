#!/usr/bin/env python3
"""Non-destructive live-device verification for MarkS cleaned & hardened build."""

import base64
import os
import re
import shlex
import socket
import subprocess
import sys
import threading
import time

FILES_DIR = "/data/user/0/com.marks.terminal/files"
ROOTD_SOCK = f"{FILES_DIR}/run/rootd.sock"
SEC_AUDIT_LOG = f"{FILES_DIR}/logs/security-audit.log"
ROOT_AUDIT_LOG = f"{FILES_DIR}/run/audit.log"

RESULTS = []


def record(name: str, passed: bool, detail: str = "") -> None:
    status = "PASS" if passed else "FAIL"
    RESULTS.append((name, passed, detail))
    print(f"[{status}] {name}")
    if detail:
        for line in detail.rstrip().splitlines():
            print(f"    {line}")


def rpc(cmd: str, timeout: float = 15.0) -> str:
    s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    s.settimeout(timeout)
    s.connect(ROOTD_SOCK)
    try:
        s.sendall((cmd + "\n").encode("utf-8"))
        chunks = []
        while True:
            data = s.recv(65536)
            if not data:
                break
            chunks.append(data)
            if not cmd.startswith("EXEC ") and cmd != "LIST":
                if b"\n" in data:
                    break
            elif cmd == "LIST":
                joined = b"".join(chunks)
                if joined == b"END\n" or joined.endswith(b"\nEND\n"):
                    break
        return b"".join(chunks).decode("utf-8", errors="replace")
    finally:
        s.close()


def exec_container(cmd: str, timeout: float = 20.0) -> str:
    clean = cmd.replace("\n", ";")
    return rpc(f"EXEC {clean}", timeout=timeout)


def ns_host(args: list[str], timeout: float = 15.0) -> tuple[int, str]:
    proc = subprocess.run(
        ["nsenter", "-t", "1", "-m", "--", "env", "PATH=/system/bin:/system/xbin", *args],
        capture_output=True,
        text=True,
        timeout=timeout,
    )
    return proc.returncode, (proc.stdout + proc.stderr).strip()


def read_tail(path: str, max_bytes: int = 32768) -> str:
    if not os.path.exists(path):
        return ""
    with open(path, "rb") as f:
        f.seek(0, os.SEEK_END)
        sz = f.tell()
        f.seek(max(0, sz - max_bytes), os.SEEK_SET)
        return f.read().decode("utf-8", errors="replace")


def check_bootstrap_and_removed() -> None:
    bver_path = f"{FILES_DIR}/.marks-bootstrap-version"
    bver = open(bver_path).read().strip() if os.path.exists(bver_path) else ""
    record("1.1 Bootstrap version == 3-r6-b6", bver == "3-r6-b6", f"actual={bver!r}")

    out_bin = exec_container("test ! -e /usr/local/bin/marks-backup && echo BACKUP_BIN_REMOVED || echo STILL_EXISTS").strip()
    record("1.2 /usr/local/bin/marks-backup removed", out_bin == "BACKUP_BIN_REMOVED", out_bin)

    sec_before_len = os.path.getsize(SEC_AUDIT_LOG) if os.path.exists(SEC_AUDIT_LOG) else 0
    out_bridge = exec_container("marks-bridge backup list 2>&1; echo BACKUP_OP_RC=$?").strip()
    has_rc_nonzero = ("BACKUP_OP_RC=0" not in out_bridge) and ("BACKUP_OP_RC=" in out_bridge)
    has_err = ("ERR_UNSUPPORTED" in out_bridge) or ("unsupported" in out_bridge.lower())
    record("1.3 marks-bridge backup list rejected", has_rc_nonzero and has_err, out_bridge)

    time.sleep(0.3)
    sec_tail = read_tail(SEC_AUDIT_LOG)
    if os.path.exists(SEC_AUDIT_LOG) and os.path.getsize(SEC_AUDIT_LOG) >= sec_before_len:
        with open(SEC_AUDIT_LOG, "rb") as f:
            f.seek(sec_before_len)
            sec_delta = f.read().decode("utf-8", errors="replace")
    else:
        sec_delta = sec_tail
    has_rejected = ("[BRIDGE_REJECTED]" in sec_delta) and ("backup" in sec_delta)
    record("1.4 security-audit.log records [BRIDGE_REJECTED] backup", has_rejected, sec_delta or "(empty)")

    list_out = rpc("LIST")
    session_envs = []
    ok_env = False
    for line in list_out.splitlines():
        if not line.startswith("SESSION "):
            continue
        parts = line.split(" ", 10)
        if len(parts) < 11:
            continue
        sid, suuid, spid, salive = parts[1], parts[2], int(parts[3]), parts[6]
        if salive != "1" or spid <= 1:
            continue
        env_path = f"/proc/{spid}/environ"
        if os.path.exists(env_path):
            raw = open(env_path, "rb").read().decode("utf-8", errors="replace").split("\x00")
            kv = dict(item.split("=", 1) for item in raw if "=" in item)
            got_id = kv.get("MARKS_SESSION_ID")
            got_uuid = kv.get("MARKS_SESSION_UUID")
            session_envs.append(f"pid={spid} id={sid}/{got_id} uuid={suuid}/{got_uuid}")
            if got_id == sid and got_uuid == suuid and len(suuid) >= 8:
                ok_env = True
                break
    record("1.5 Live PTY has MARKS_SESSION_ID & MARKS_SESSION_UUID", ok_env, "\n".join(session_envs) or list_out)


def check_proxy_and_audit() -> None:
    sec_before = os.path.getsize(SEC_AUDIT_LOG) if os.path.exists(SEC_AUDIT_LOG) else 0

    out_set = exec_container("marks-proxy --set 'http://user:LiveSecret42@127.0.0.1:8899' --scope temp").strip()
    out_ls = exec_container("ls -l /run/marks/net/proxy.env").strip()
    out_env = exec_container("cat /run/marks/net/proxy.env").strip()
    out_status = exec_container("marks-proxy status").strip()
    ok1 = (
        "-rw-------" in out_ls
        and "export HTTP_PROXY='http://user:LiveSecret42@127.0.0.1:8899'" in out_env
        and "http://***@127.0.0.1:8899" in out_status
        and "LiveSecret42" not in out_status
        and "LiveSecret42" not in out_set
    )
    record("2.1 marks-proxy --scope temp syncs 0600 proxy.env & redacts secret in status", ok1, f"{out_ls}\n{out_status}")

    out2 = exec_container(
        "marks-proxy --set 'http://127.0.0.1:8898' --scope session >/dev/null && "
        "marks-proxy --unset --scope temp >/dev/null && "
        "cat /run/marks/net/proxy.env && marks-proxy status"
    ).strip()
    ok2 = ("127.0.0.1:8898" in out2) and ("scope=session" in out2) and ("8899" not in out2)
    record("2.2 marks-proxy --scope session takes over after --unset temp immediately", ok2, out2)

    out3 = exec_container("marks-proxy --unset --scope all && cat /run/marks/net/proxy.env 2>&1 || true").strip()
    ok3 = ("8898" not in out3) and ("8899" not in out3) and ("export HTTP_PROXY=" not in out3)
    record("2.3 marks-proxy --unset --scope all clears proxy.env cleanly", ok3, out3)

    time.sleep(0.3)
    with open(SEC_AUDIT_LOG, "rb") as f:
        f.seek(min(sec_before, os.path.getsize(SEC_AUDIT_LOG)))
        delta = f.read().decode("utf-8", errors="replace")
    ok4 = ("[BRIDGE_OP]" in delta) and ("proxy " in delta) and ("LiveSecret42" not in delta)
    record("2.4 security-audit.log records [BRIDGE_OP] proxy without LiveSecret42", ok4, delta or "(empty)")


def check_hostexec_and_seccomp() -> None:
    audit_before = os.path.getsize(ROOT_AUDIT_LOG) if os.path.exists(ROOT_AUDIT_LOG) else 0

    nested_script = "id"
    for _ in range(5):
        nested_script = f"sh -c {shlex.quote(nested_script)}"
    nested_b64 = base64.b64encode(nested_script.encode("utf-8")).decode("ascii")
    deep_cmd = (
        f'python3 -c \'import base64,subprocess; '
        f's=base64.b64decode("{nested_b64}").decode(); '
        f'p=subprocess.run(["asu","sh","-c",s],capture_output=True,text=True); '
        f'print((p.stdout+p.stderr).strip()); print("RC="+str(p.returncode))\''
    )

    payloads = [
        ("3.1a Block deep nesting (>=6 shell levels)", deep_cmd),
        ("3.1b Block multi-arg eval", """asu sh -c 'eval "sh" "-c" "rm -rf /system/x"' 2>&1; echo RC=$?"""),
        ("3.1c Block command-pos $()", """asu sh -c '$(echo rm) -rf /system/x' 2>&1; echo RC=$?"""),
        ("3.1d Block backtick subshell", """asu sh -c '`echo rm` -rf /system/x' 2>&1; echo RC=$?"""),
        ("3.1e Block nsenter", """asu nsenter -t 1 -m sh 2>&1; echo RC=$?"""),
        ("3.1f Block unshare", """asu unshare -m sh 2>&1; echo RC=$?"""),
        ("3.1g Block reboot", """asu reboot 2>&1; echo RC=$?"""),
    ]
    for label, cmd in payloads:
        out = exec_container(cmd).strip()
        record(label, "RC=126" in out, out)

    out_id = exec_container("asu id 2>&1; echo RC=$?").strip()
    record("3.2a Benign control: asu id -> uid=0 & RC=0", ("uid=0" in out_id) and ("RC=0" in out_id), out_id)

    out_uname = exec_container("""asu sh -c 'echo "$(uname -m)"' 2>&1; echo RC=$?""").strip()
    record("3.2b Benign control: subshell arg echo -> aarch64 & RC=0", ("aarch64" in out_uname) and ("RC=0" in out_uname), out_uname)

    out_seccomp = exec_container("asu grep -E '^(NoNewPrivs|Seccomp):' /proc/self/status").strip()
    ok_seccomp = bool(re.search(r"NoNewPrivs:\s+1", out_seccomp) and re.search(r"Seccomp:\s+2", out_seccomp))
    record("3.3 arm64 Seccomp-BPF active in host-exec child (NoNewPrivs=1, Seccomp=2)", ok_seccomp, out_seccomp)

    time.sleep(0.2)
    with open(ROOT_AUDIT_LOG, "rb") as f:
        f.seek(min(audit_before, os.path.getsize(ROOT_AUDIT_LOG)))
        audit_delta = f.read().decode("utf-8", errors="replace")
    record("3.4 run/audit.log records fresh HOSTEXEC_BLOCKED entries", "HOSTEXEC_BLOCKED" in audit_delta, "\n".join(audit_delta.splitlines()[-8:]))


def check_native_stability() -> None:
    t0 = time.monotonic()
    out_stop = exec_container("""asu sh -c 'kill -STOP $$' 2>&1; echo STOP_RC=$?""", timeout=10.0).strip()
    dt_stop = time.monotonic() - t0
    record("4.1 WIFSTOPPED child killed cleanly (STOP_RC=137, <4s)", ("STOP_RC=137" in out_stop) and dt_stop < 4.0, f"elapsed={dt_stop:.2f}s\n{out_stop}")

    t1 = time.monotonic()
    out_pipe = exec_container("dd if=/dev/zero bs=1048576 count=6 2>/dev/null | asu sh -c 'sleep 0.2; wc -c'; echo PIPE_RC=$?", timeout=25.0).strip()
    dt_pipe = time.monotonic() - t1
    ok_pipe = ("6291456" in out_pipe) and ("PIPE_RC=0" in out_pipe)
    record("4.2 6 MiB stdin backpressure completes cleanly", ok_pipe, f"elapsed={dt_pipe:.2f}s\n{out_pipe}")

    # Slowloris test: trickle 1 byte every 0.25s without \n; rootd enforces ~2s monotonic deadline.
    conc_res = {"reply": "", "dt": -1.0}

    def run_conc_ping() -> None:
        time.sleep(0.35)
        tp = time.monotonic()
        conc_res["reply"] = rpc("PING", timeout=4.0).strip()
        conc_res["dt"] = time.monotonic() - tp

    t_thr = threading.Thread(target=run_conc_ping, daemon=True)
    s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    s.settimeout(6.0)
    s.connect(ROOTD_SOCK)
    t_slow_start = time.monotonic()
    t_thr.start()
    closed_reason = ""
    try:
        for _ in range(20):
            elapsed = time.monotonic() - t_slow_start
            try:
                s.sendall(b"P")
                s.settimeout(0.05)
                try:
                    r = s.recv(1024)
                    if r == b"":
                        closed_reason = f"EOF at {elapsed:.2f}s"
                        break
                    else:
                        closed_reason = f"reply={r!r} at {elapsed:.2f}s"
                        if b"ERR" in r:
                            break
                except socket.timeout:
                    pass
                finally:
                    s.settimeout(6.0)
            except OSError as e:
                closed_reason = f"OSError={e} at {elapsed:.2f}s"
                break
            time.sleep(0.25)
    finally:
        s.close()
    dt_slow = time.monotonic() - t_slow_start
    t_thr.join(timeout=5.0)
    tp2 = time.monotonic()
    after_pong = rpc("PING", timeout=1.0).strip()
    after_ms = (time.monotonic() - tp2) * 1000.0
    ok_slow = (
        bool(closed_reason)
        and (1.8 <= dt_slow <= 3.5)
        and conc_res["reply"] == "PONG"
        and after_pong == "PONG"
        and after_ms < 200.0
    )
    record(
        "4.3 rootd.sock Slowloris 2s monotonic timeout & immediate recovery",
        ok_slow,
        f"slow_dt={dt_slow:.2f}s ({closed_reason}) queued_PING={conc_res['reply']}({conc_res['dt']:.2f}s) post_PING={after_pong}({after_ms:.1f}ms)",
    )


def check_saf_background_gate() -> None:
    rc_home, out_home = ns_host(["/system/bin/input", "keyevent", "KEYCODE_HOME"])
    time.sleep(1.5)
    _, win_out = ns_host(["/system/bin/dumpsys", "window"])
    focus_lines = [l.strip() for l in win_out.splitlines() if "mCurrentFocus" in l or "mFocusedApp" in l]
    not_focused = not any("com.marks.terminal" in l for l in focus_lines)

    t0 = time.monotonic()
    pick_out = exec_container("marks-file-pick 2>&1; echo PICK_RC=$?", timeout=10.0).strip()
    dt_pick = time.monotonic() - t0
    ok_pick = (
        not_focused
        and dt_pick < 2.5
        and ("PICK_RC=0" not in pick_out)
        and ("PICK_RC=" in pick_out)
        and ("ERR_UI_BACKGROUND" in pick_out or "background" in pick_out.lower())
    )

    rc_fg, out_fg = ns_host(["/system/bin/am", "start", "-W", "-n", "com.marks.terminal/.MainActivity"])
    time.sleep(0.8)
    record(
        "5.1 SAF marks-file-pick fails fast when app backgrounded",
        ok_pick and rc_fg == 0,
        f"home_rc={rc_home} focus={focus_lines} elapsed={dt_pick:.2f}s fg_rc={rc_fg}\n{pick_out}",
    )


def check_doctor() -> None:
    doc_out = exec_container("marks-doctor", timeout=20.0)
    ok_doc = (
        "marks-doctor (HEALTHY)" in doc_out
        and "rootd_alive=true" in doc_out
        and "ns_ok=true" in doc_out
        and "bridge_sock=true" in doc_out
        and "rootfs_ok=true" in doc_out
    )
    record("6.1 marks-doctor reports HEALTHY with rootd/ns/bridge/rootfs true", ok_doc, doc_out)


def main() -> int:
    check_bootstrap_and_removed()
    check_proxy_and_audit()
    check_hostexec_and_seccomp()
    check_native_stability()
    check_saf_background_gate()
    check_doctor()
    passed = sum(1 for _, ok, _ in RESULTS if ok)
    total = len(RESULTS)
    print(f"\nSUMMARY: {passed}/{total} PASSED")
    return 0 if passed == total else 1


if __name__ == "__main__":
    raise SystemExit(main())
