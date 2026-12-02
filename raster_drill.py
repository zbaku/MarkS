#!/usr/bin/env python3
"""High-frequency raster-rendering stress drill for MarkS terminal.

Generates a fast-refreshing TUI frame that heavily exercises
BoxDrawingRenderer: box drawing (U+2500..257F), block elements
(U+2580..259F) and braille patterns (U+2800..28FF).
"""
import sys
import time

FRAMES = 360
INTERVAL = 0.008  # ~125 fps output pressure
W = 38

DOTS = "⠋⠙⠹⠸⠼⠴⠦⠧⠇⠏"
BLOCKS = "▁▂▃▄▅▆▇█"

start = time.time()
for f in range(FRAMES):
    out = [
        "\033[H\033[2J",
        "┌" + "─" * W + "┐\n",
        "│ HIGH-FREQ RASTER DRILL  f=%04d │\n" % f,
        "├" + "─" * W + "┤\n",
    ]
    p = int(f / FRAMES * (W - 4))
    bar = "█" * p + "░" * (W - 4 - p)
    out.append("│ " + bar + " │\n")
    out.append("│ " + DOTS[f % len(DOTS)] + " ⠿ ⣿ " + "─" * (W - 9) + "│\n")
    out.append("├" + "┼" + "─" * (W - 2) + "┤\n")
    out.append("│ " + ("┬┴├┤┼│─" * 6) + " │\n")
    out.append("└" + "─" * W + "┘\n")
    sys.stdout.write("".join(out))
    sys.stdout.flush()
    time.sleep(INTERVAL)

elapsed = time.time() - start
sys.stdout.write(
    "\nRASTER_DRILL_DONE frames=%d elapsed=%.3f fps=%.1f\n"
    % (FRAMES, elapsed, FRAMES / elapsed)
)
sys.stdout.flush()
