from pathlib import Path
from PIL import Image, ImageDraw

root = Path(__file__).resolve().parent.parent
ui = root / "src" / "ui"
frames = {}

bg = (59, 24, 34)
capsule = Image.open(root / "assets" / "medicine_capsule.png").convert("RGBA")
capsule = capsule.resize((120, 120), Image.Resampling.NEAREST)
canvas = Image.new("RGBA", (192, 144))
canvas.paste(capsule, (36, 12))
colors = [(0, 0, 0, 0)]
indices = bytearray()
for r, g, b, a in canvas.getdata():
    color = (r, g, b, a) if a else colors[0]
    if color not in colors:
        colors.append(color)
    indices.append(colors.index(color))
palette = bytearray()
for r, g, b, a in colors:
    palette.extend((b, g, r, a))
palette.extend(bytes(1024 - len(palette)))
frames["medication"] = bytes(palette) + bytes(indices)

for name in ("exercise", "water", "meeting", "reading"):
    im = Image.new("RGB", (32, 24), bg)
    d = ImageDraw.Draw(im)
    dark = "#322434"
    if name == "exercise":
        d.rectangle((5, 10, 27, 14), fill="#a8b8c6", outline=dark)
        for x in (4, 8, 21, 25):
            d.rectangle((x, 5, x + 3, 19), fill="#537ba0", outline=dark)
            d.line((x + 1, 7, x + 1, 16), fill="#9fd5e9")
    elif name == "water":
        d.polygon([(16, 2), (25, 14), (25, 18), (21, 21), (11, 21), (7, 17), (8, 13)], fill="#4d9fdf", outline=dark)
        d.line([(11, 14), (10, 17), (13, 19)], fill="#b6efff", width=2)
    elif name == "meeting":
        d.rounded_rectangle((4, 4, 22, 15), radius=3, fill="#74b5e2", outline=dark)
        d.polygon([(8, 14), (8, 19), (14, 14)], fill="#74b5e2")
        d.rounded_rectangle((14, 10, 28, 20), radius=2, fill="#e9a35f", outline=dark)
        d.line((7, 8, 18, 8), fill="#e7f6ff")
    else:
        d.polygon([(3, 5), (10, 4), (16, 7), (22, 4), (28, 5), (28, 19), (21, 18), (16, 21), (10, 18), (3, 19)], fill="#e9b766", outline=dark)
        d.polygon([(5, 6), (11, 6), (15, 9), (15, 18), (10, 16), (5, 17)], fill="#f7e6be")
        d.polygon([(17, 9), (22, 6), (26, 6), (26, 17), (21, 16), (17, 18)], fill="#f7e6be")
    im = im.resize((192, 144), Image.Resampling.NEAREST).quantize(colors=32)
    pal = im.getpalette()
    palette = bytearray()
    for i in range(256):
        r, g, b = pal[3 * i : 3 * i + 3] if 3 * i + 3 <= len(pal) else (0, 0, 0)
        palette.extend((b, g, r, 255))
    frames[name] = bytes(palette) + im.tobytes()

header = ['#pragma once', '#include <lvgl.h>', '#ifdef __cplusplus', 'extern "C" {', '#endif']
lines = ['#include "pixel_art.h"']
for name, data in frames.items():
    w, h = (192, 144)
    header.append(f'extern const lv_img_dsc_t grs_art_{name};')
    lines.append(f'static const uint8_t art_{name}[] = {{')
    for i in range(0, len(data), 24):
        lines.append('    ' + ','.join(f'0x{x:02x}' for x in data[i : i + 24]) + ',')
    lines.append('};')
    lines.append(
        f'const lv_img_dsc_t grs_art_{name} = {{ .header = {{ .cf = LV_IMG_CF_INDEXED_8BIT, .always_zero = 0, .reserved = 0, .w = {w}, .h = {h} }}, .data_size = sizeof(art_{name}), .data = art_{name} }};'
    )
header.extend(['#ifdef __cplusplus', '}', '#endif', ''])
(ui / 'pixel_art.h').write_text("\n".join(header), encoding="utf-8")
(ui / 'pixel_art.c').write_text("\n".join(lines) + "\n", encoding="utf-8")
