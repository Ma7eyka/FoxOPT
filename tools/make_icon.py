"""Generates the FoxOPT icon: a 32x32 pixel-art geometric fox, scaled x4 to 128x128.

Usage: python tools/make_icon.py <out.png> [<out2.png> ...]   (no dependencies)
"""
import struct
import sys
import zlib

SLATE = (0x1E, 0x1E, 0x24)
SLATE_EDGE = (0x2C, 0x2C, 0x35)
ORANGE = (0xFF, 0x55, 0x00)
RED = (0xD3, 0x2F, 0x2F)
WHITE = (0xF4, 0xF1, 0xEC)
N = 32


def inside(poly, x, y):
    """Even-odd point-in-polygon test at the pixel centre."""
    px, py, hit = x + 0.5, y + 0.5, False
    for (x1, y1), (x2, y2) in zip(poly, poly[1:] + poly[:1]):
        if (y1 > py) != (y2 > py) and px < x1 + (py - y1) * (x2 - x1) / (y2 - y1):
            hit = not hit
    return hit


def draw():
    img = [[None] * N for _ in range(N)]
    # rounded dark-slate tile with a 1 px lighter rim
    for y in range(N):
        for x in range(N):
            dx, dy = min(x, N - 1 - x), min(y, N - 1 - y)
            if dx + dy < 3 and dx < 3 and dy < 3 and (3 - dx) ** 2 + (3 - dy) ** 2 > 10:
                continue  # transparent corner
            edge = dx == 0 or dy == 0 or (dx + dy < 4 and min(dx, dy) < 2)
            img[y][x] = SLATE_EDGE if edge else SLATE

    def fill(poly, colour):
        for y in range(N):
            for x in range(N):
                if inside(poly, x, y):
                    img[y][x] = colour

    # ears (left lit, right in shadow) with dark inner ears
    fill([(5, 3), (14, 11), (5, 14)], ORANGE)
    fill([(27, 3), (18, 11), (27, 14)], RED)
    fill([(7, 7), (11, 11), (7, 12)], SLATE)
    fill([(25, 7), (21, 11), (25, 12)], SLATE)
    # head: two facets meeting at the centre line, chin at the bottom
    fill([(5, 11), (16, 11), (16, 28), (5, 17)], ORANGE)
    fill([(16, 11), (27, 11), (27, 17), (16, 28)], RED)
    # white cheeks and muzzle
    fill([(5, 17), (12, 18), (16, 28)], WHITE)
    fill([(27, 17), (20, 18), (16, 28)], WHITE)
    fill([(12, 19), (16, 17), (20, 19), (16, 28)], WHITE)
    # eyes and nose
    for x, y in ((10, 13), (11, 13), (20, 13), (21, 13), (11, 14), (20, 14)):
        img[y][x] = SLATE
    for x, y in ((15, 25), (16, 25), (15, 26), (16, 26)):
        img[y][x] = SLATE
    return img


def png(img, scale):
    size = N * scale
    rows = []
    for y in range(size):
        row = bytearray([0])
        for x in range(size):
            c = img[y // scale][x // scale]
            row += bytes((*c, 255)) if c else bytes(4)
        rows.append(bytes(row))

    def chunk(kind, data):
        return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data) & 0xFFFFFFFF)

    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", size, size, 8, 6, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(b"".join(rows), 9)) + chunk(b"IEND", b""))


if __name__ == "__main__":
    data = png(draw(), 4)
    for out in sys.argv[1:]:
        with open(out, "wb") as f:
            f.write(data)
        print(out, len(data), "bytes")
