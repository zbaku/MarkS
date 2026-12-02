#!/bin/bash
# Multi-agent concurrent workload simulator (read-only w.r.t. app source).
# Runs several background agents for DURATION seconds: CPU churn, file IO, text flood.
DURATION="${1:-90}"
BASE=/sdcard/agent-stress
mkdir -p "$BASE"

# Agent 1: CPU churn
(
  x=0
  end=$(( $(date +%s) + DURATION ))
  while [ "$(date +%s)" -lt "$end" ]; do
    x=$((x+1))
    [ $((x % 50000)) -eq 0 ] && sleep 0.01
  done
) >/dev/null 2>&1 &
P1=$!

# Agent 2: file read/write churn
(
  end=$(( $(date +%s) + DURATION ))
  i=0
  while [ "$(date +%s)" -lt "$end" ]; do
    f="$BASE/f$((i % 40))"
    head -c 4096 /dev/zero > "$f"
    cat "$f" > /dev/null
    i=$((i+1))
    [ $((i % 200)) -eq 0 ] && sleep 0.01
  done
) >/dev/null 2>&1 &
P2=$!

# Agent 3: text flood to PTY (drives VT parse + render)
(
  end=$(( $(date +%s) + DURATION ))
  while [ "$(date +%s)" -lt "$end" ]; do
    seq 1 400 | awk '{printf "AGENT3 line %05d data_%s\n", $1, ($1%7==0?"ALPHA":"beta")}'
  done
) >/dev/null 2>&1 &
P3=$!

echo "AGENTS_STARTED pids=$P1,$P2,$P3 duration=$DURATION"
wait
echo "AGENTS_DONE"
