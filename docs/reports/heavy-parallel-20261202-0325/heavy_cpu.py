#!/usr/bin/env python3
"""Heavy multi-process CPU saturation: spawn one busy process per core."""
import multiprocessing as mp
import sys
import time


def burn(stop_at: float) -> int:
    x = 1
    acc = 0
    while time.time() < stop_at:
        for i in range(200000):
            x = (x * 16807 + i) % 2147483647
        acc += x
    return acc


if __name__ == "__main__":
    seconds = float(sys.argv[1]) if len(sys.argv) > 1 else 100.0
    n = mp.cpu_count()
    stop = time.time() + seconds
    procs = [mp.Process(target=burn, args=(stop,)) for _ in range(n)]
    for p in procs:
        p.start()
    for p in procs:
        p.join()
    print(f"HEAVY_CPU_DONE cores={n} seconds={seconds}")
