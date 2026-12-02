#!/usr/bin/env python3
"""Heavy multi-process crypto hashing (sha256) + openssl-style CPU churn."""
import hashlib
import multiprocessing as mp
import os
import sys
import time


def churn(stop_at: float) -> int:
    buf = os.urandom(1 << 16)
    h = hashlib.sha256()
    n = 0
    while time.time() < stop_at:
        h.update(buf)
        n += 1
        if n % 256 == 0:
            h = hashlib.sha256(h.digest())
    return n


if __name__ == "__main__":
    seconds = float(sys.argv[1]) if len(sys.argv) > 1 else 100.0
    n = max(1, mp.cpu_count() // 2)
    stop = time.time() + seconds
    procs = [mp.Process(target=churn, args=(stop,)) for _ in range(n)]
    for p in procs:
        p.start()
    for p in procs:
        p.join()
    print(f"HEAVY_HASH_DONE procs={n} seconds={seconds}")
