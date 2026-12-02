#!/usr/bin/env python3
"""Extended COLOR high-frequency raster stress drill for MarkS terminal.

~60s, 2400 frames, full-screen content, flowing ANSI-256 + RGB colors.
Exercises BoxDrawingRenderer (box drawing / block elements / braille)
with per-frame color changes and Paint-state churn.
"""
import sys
import time

FRAMES = 2400
INTERVAL = 0.025  # ~40 fps output, ~60 s total
COLS = 36
ROWS = 26
DOTS = "⠋⠙⠹⠸⠼⠴⠦⠧⠇⠏"

start = time.time()
for f in range(FRAMES):
    out = ["\033[H\033[2J"]

    # Title bar: flowing RGB true color
    r, g, b = (f * 7) % 256, (f * 11) % 256, (f * 13) % 256
    out.append("\033[38;2;%d;%d;%dm" % (r, g, b))
    out.append("┌" + "─" * COLS + "┐\n")
    out.append("│ COLOR RASTER STRESS  f=%05d │\n" % f)
    out.append("├" + "─" * COLS + "┤\n")

    # Full-screen colored box-drawing grid (color flows per row and frame)
    for row in range(ROWS - 8):
        color = 16 + ((f // 3 + row * 9) % 216)
        out.append("\033[38;5;%dm" % color)
        if row % 6 == 0:
            out.append("├" + "┼" + "─" * (COLS - 2) + "┤\n")
        else:
            out.append("│ " + ("┬┴├┤┼│─" * 5) + "│\n")

    # Colored block-element progress bar (per-segment RGB gradient)
    p = int((f % 240) / 240 * (COLS - 2))
    for seg in range(p):
        rr = (seg * 8 + f * 3) % 256
        gg = (seg * 5 + f * 7) % 256
        bb = (seg * 11 + f) % 256
        out.append("\033[48;2;%d;%d;%dm█" % (rr, gg, bb))
    out.append("\033[0m" + "░" * (COLS - 2 - p) + "│\n")

    # Braille spinner in flowing ANSI-256 color
    color = 16 + ((f * 5) % 216)
    out.append("\033[38;5;%dm│ " % color + DOTS[f % len(DOTS)] +
               " ⠿⣿ " + "─" * (COLS - 8) + "│\n")
    out.append("└" + "─" * COLS + "┘\n")
    out.append("\033[0m")  # reset paint state each frame

    sys.stdout.write("".join(out))
    sys.stdout.flush()
    time.sleep(INTERVAL)

elapsed = time.time() - start
sys.stdout.write(
    "\nCOLOR_DRILL_DONE frames=%d elapsed=%.1f fps=%.1f\n"
    % (FRAMES, elapsed, FRAMES / elapsed)
)
sys.stdout.flush()
