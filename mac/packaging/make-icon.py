#!/usr/bin/env python3
"""Draw the agy-pocket app icon and write a macOS .iconset.

Usage: make-icon.py OUT.iconset

The design matches the Android launcher icon
(android/app/src/main/res/drawable/ic_launcher_foreground.xml): a ">_"
terminal prompt on a dark rounded square. The Android glyph is drawn on a
108-unit canvas whose visible part under a launcher mask is about 18..90;
that part is mapped onto the rounded square of Apple's 1024 px icon grid
(an 824 px square at 100 px, corner radius 185 px).

Pure Python (zlib only), no randomness and no timestamps, so the same
script gives the same PNG bytes every time. `iconutil -c icns` turns the
iconset into AppIcon.icns.
"""

import math
import struct
import sys
import zlib
from pathlib import Path

BACKGROUND = (0x1E, 0x1E, 0x2E)  # @color/ic_launcher_background
CHEVRON = (0xB5, 0xC4, 0xFF)
UNDERSCORE = (0xE5, 0xE5, 0xE5)

# Android vector paths, in its 108-unit viewport.
CHEVRON_PATH = [(36, 38), (41, 33), (60, 52), (41, 71), (36, 66), (50, 52)]
UNDERSCORE_RECT = (58, 66, 74, 72)  # x0, y0, x1, y1

# Apple's macOS icon grid, in 1024 px.
GRID = 1024.0
SQUARE = (100.0, 100.0, 924.0, 924.0)
RADIUS = 185.0
VISIBLE = (18.0, 90.0)  # the part of the Android canvas a launcher shows

SUBSAMPLES = 4  # rows of samples per pixel; columns use exact coverage

# (file name, pixel size) of a complete .iconset.
ICONSET = [
    ("icon_16x16.png", 16),
    ("icon_16x16@2x.png", 32),
    ("icon_32x32.png", 32),
    ("icon_32x32@2x.png", 64),
    ("icon_128x128.png", 128),
    ("icon_128x128@2x.png", 256),
    ("icon_256x256.png", 256),
    ("icon_256x256@2x.png", 512),
    ("icon_512x512.png", 512),
    ("icon_512x512@2x.png", 1024),
]


def to_grid(x, y):
    """Android viewport units to 1024 px grid units."""
    lo, hi = VISIBLE
    scale = (SQUARE[2] - SQUARE[0]) / (hi - lo)
    return SQUARE[0] + (x - lo) * scale, SQUARE[1] + (y - lo) * scale


def rounded_rect_span(y, rect, r):
    x0, y0, x1, y1 = rect
    if y < y0 or y >= y1:
        return []
    if y < y0 + r:
        dy = y0 + r - y
    elif y > y1 - r:
        dy = y - (y1 - r)
    else:
        return [(x0, x1)]
    dx = math.sqrt(max(r * r - dy * dy, 0.0))
    return [(x0 + r - dx, x1 - r + dx)]


def rect_span(y, rect):
    x0, y0, x1, y1 = rect
    return [(x0, x1)] if y0 <= y < y1 else []


def polygon_spans(y, points):
    """Even-odd spans of a closed polygon on the horizontal line at y."""
    xs = []
    n = len(points)
    for i in range(n):
        (ax, ay), (bx, by) = points[i], points[(i + 1) % n]
        if (ay <= y < by) or (by <= y < ay):
            xs.append(ax + (y - ay) * (bx - ax) / (by - ay))
    xs.sort()
    return list(zip(xs[0::2], xs[1::2]))


def add_span(row, x0, x1, weight):
    """Add exact horizontal coverage of [x0, x1) (pixel units) to row."""
    n = len(row)
    x0, x1 = max(x0, 0.0), min(x1, float(n))
    if x1 <= x0:
        return
    i0, i1 = int(x0), int(x1)
    if i0 == i1:
        row[i0] += (x1 - x0) * weight
        return
    row[i0] += (i0 + 1 - x0) * weight
    for i in range(i0 + 1, i1):
        row[i] += weight
    if i1 < n:
        row[i1] += (x1 - i1) * weight


def render(size):
    """RGBA bytes (not premultiplied) of the icon at size x size px."""
    k = size / GRID  # grid units to pixels
    square = tuple(v * k for v in SQUARE)
    radius = RADIUS * k
    chevron = [tuple(c * k for c in to_grid(x, y)) for x, y in CHEVRON_PATH]
    ux0, uy0 = to_grid(UNDERSCORE_RECT[0], UNDERSCORE_RECT[1])
    ux1, uy1 = to_grid(UNDERSCORE_RECT[2], UNDERSCORE_RECT[3])
    underscore = (ux0 * k, uy0 * k, ux1 * k, uy1 * k)
    layers = [
        (BACKGROUND, lambda y: rounded_rect_span(y, square, radius)),
        (CHEVRON, lambda y: polygon_spans(y, chevron)),
        (UNDERSCORE, lambda y: rect_span(y, underscore)),
    ]
    out = bytearray()
    w = 1.0 / SUBSAMPLES
    for py in range(size):
        covs = []
        for _, spans in layers:
            row = [0.0] * size
            for s in range(SUBSAMPLES):
                y = py + (s + 0.5) * w
                for x0, x1 in spans(y):
                    add_span(row, x0, x1, w)
            covs.append(row)
        out.append(0)  # PNG filter type 0 for this row
        for px in range(size):
            # Premultiplied "over", bottom layer first.
            r = g = b = a = 0.0
            for (color, _), row in zip(layers, covs):
                c = min(max(row[px], 0.0), 1.0)
                r = color[0] * c + r * (1 - c)
                g = color[1] * c + g * (1 - c)
                b = color[2] * c + b * (1 - c)
                a = c + a * (1 - c)
            if a > 0:
                pixel = (r / a, g / a, b / a, a * 255)
            else:
                pixel = (0, 0, 0, 0)
            out.extend(min(255, max(0, int(round(v)))) for v in pixel)
    return bytes(out)


def png(size, raw):
    def chunk(kind, data):
        body = kind + data
        return struct.pack(">I", len(data)) + body + struct.pack(">I", zlib.crc32(body))

    header = struct.pack(">IIBBBBB", size, size, 8, 6, 0, 0, 0)  # 8-bit RGBA
    return (
        b"\x89PNG\r\n\x1a\n"
        + chunk(b"IHDR", header)
        + chunk(b"IDAT", zlib.compress(raw, 9))
        + chunk(b"IEND", b"")
    )


def main():
    if len(sys.argv) != 2 or not sys.argv[1].endswith(".iconset"):
        sys.exit("usage: make-icon.py OUT.iconset")
    out = Path(sys.argv[1])
    out.mkdir(parents=True, exist_ok=True)
    cache = {}
    for name, size in ICONSET:
        if size not in cache:
            cache[size] = png(size, render(size))
        (out / name).write_bytes(cache[size])


if __name__ == "__main__":
    main()
