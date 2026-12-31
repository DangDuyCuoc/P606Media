#!/usr/bin/env python3
"""Generate crisp Black & Gold PNG launcher icon (256x256) and TV banner (320x180) for P6-06 Media."""
import math
import os
import struct
import sys
import zlib


def write_png(path: str, w: int, h: int, rgba: bytearray) -> None:
    os.makedirs(os.path.dirname(path), exist_ok=True)
    raw = bytearray()
    stride = w * 4
    for y in range(h):
        raw.append(0)
        raw.extend(rgba[y * stride : (y + 1) * stride])

    def chunk(tag: bytes, data: bytes) -> bytes:
        crc = zlib.crc32(tag + data) & 0xFFFFFFFF
        return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", crc)

    ihdr = struct.pack(">IIBBBBB", w, h, 8, 6, 0, 0, 0)
    png = b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr) + chunk(b"IDAT", zlib.compress(bytes(raw), 9)) + chunk(b"IEND", b"")
    with open(path, "wb") as f:
        f.write(png)


def blend(buf: bytearray, w: int, h: int, x: int, y: int, r: int, g: int, b: int, a: float) -> None:
    if x < 0 or y < 0 or x >= w or y >= h or a <= 0:
        return
    i = (y * w + x) * 4
    inv = 1.0 - a
    buf[i] = min(255, int(r * a + buf[i] * inv))
    buf[i + 1] = min(255, int(g * a + buf[i + 1] * inv))
    buf[i + 2] = min(255, int(b * a + buf[i + 2] * inv))
    buf[i + 3] = 255


def draw_disc_play_emblem(buf: bytearray, w: int, h: int, cx: float, cy: float, radius: float) -> None:
    for y in range(max(0, int(cy - radius - 4)), min(h, int(cy + radius + 5))):
        for x in range(max(0, int(cx - radius - 4)), min(w, int(cx + radius + 5))):
            dx = x - cx
            dy = y - cy
            d = math.hypot(dx, dy)
            # Outer gold disc ring
            if radius * 0.36 <= d <= radius:
                ang = math.atan2(dy, dx)
                sheen = 0.5 + 0.5 * math.sin(ang * 2.0 + 0.7)
                r = int(218 + 37 * sheen)
                g = int(162 + 56 * sheen)
                b = int(38 + 42 * sheen)
                edge = 1.0
                if d > radius - 1.5:
                    edge = max(0.0, (radius - d) / 1.5)
                elif d < radius * 0.36 + 1.5:
                    edge = max(0.0, (d - radius * 0.36) / 1.5)
                blend(buf, w, h, x, y, r, g, b, edge)
            # Inner dark core
            if d < radius * 0.36:
                blend(buf, w, h, x, y, 14, 18, 28, 1.0)
            # Thin inner gold ring
            if abs(d - radius * 0.36) <= 2.0:
                blend(buf, w, h, x, y, 255, 224, 120, 0.9)

    # Play triangle centered inside disc
    tri_r = radius * 0.30
    x1, y1 = cx - tri_r * 0.55, cy - tri_r * 0.85
    x2, y2 = cx - tri_r * 0.55, cy + tri_r * 0.85
    x3, y3 = cx + tri_r * 0.95, cy

    def sign(px, py, ax, ay, bx, by):
        return (px - bx) * (ay - by) - (ax - bx) * (py - by)

    for y in range(int(y1 - 2), int(y2 + 3)):
        for x in range(int(x1 - 2), int(x3 + 3)):
            d1 = sign(x, y, x1, y1, x2, y2)
            d2 = sign(x, y, x2, y2, x3, y3)
            d3 = sign(x, y, x3, y3, x1, y1)
            has_neg = (d1 < 0) or (d2 < 0) or (d3 < 0)
            has_pos = (d1 > 0) or (d2 > 0) or (d3 > 0)
            if not (has_neg and has_pos):
                blend(buf, w, h, x, y, 255, 213, 79, 1.0)


def make_launcher_icon(path: str) -> None:
    w = h = 256
    buf = bytearray(w * h * 4)
    for y in range(h):
        for x in range(w):
            i = (y * w + x) * 4
            # Deep obsidian radial gradient
            d = math.hypot(x - 128, y - 128) / 180.0
            v = max(0.0, 1.0 - d)
            buf[i] = int(11 + 14 * v)
            buf[i + 1] = int(14 + 18 * v)
            buf[i + 2] = int(22 + 26 * v)
            buf[i + 3] = 255
    # Gold rounded border
    for y in range(h):
        for x in range(w):
            if 10 <= x < w - 10 and 10 <= y < h - 10:
                if x < 16 or x >= w - 16 or y < 16 or y >= h - 16:
                    blend(buf, w, h, x, y, 255, 213, 79, 0.85)
    draw_disc_play_emblem(buf, w, h, 128, 128, 86)
    write_png(path, w, h, buf)


def make_tv_banner(path: str) -> None:
    w, h = 320, 180
    buf = bytearray(w * h * 4)
    for y in range(h):
        for x in range(w):
            i = (y * w + x) * 4
            v = 1.0 - (x / float(w)) * 0.45
            buf[i] = int(12 + 12 * v)
            buf[i + 1] = int(16 + 16 * v)
            buf[i + 2] = int(26 + 22 * v)
            buf[i + 3] = 255
    # Top and bottom gold accent lines
    for x in range(16, w - 16):
        for y in (12, 13, h - 14, h - 13):
            blend(buf, w, h, x, y, 255, 213, 79, 0.85)
    draw_disc_play_emblem(buf, w, h, 96, 90, 56)
    # Minimal geometric bars representing "P6-06 MEDIA" on right
    for k, bar_w in enumerate([110, 82, 96]):
        y0 = 64 + k * 20
        for y in range(y0, y0 + 10):
            for x in range(178, 178 + bar_w):
                blend(buf, w, h, x, y, 255, 213, 79, 0.9 if k == 0 else 0.45)
    write_png(path, w, h, buf)


if __name__ == "__main__":
    out_dir = sys.argv[1]
    make_launcher_icon(os.path.join(out_dir, "ic_launcher.png"))
    make_tv_banner(os.path.join(out_dir, "tv_banner.png"))
    print("Generated P6-06 Media icon & TV banner in", out_dir)
