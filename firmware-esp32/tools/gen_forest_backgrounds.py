from pathlib import Path
from PIL import Image, ImageOps

root = Path(__file__).resolve().parent.parent
src = Image.open(root / "assets/forest_time_reference.png").convert("RGB")
w, h = src.size
assert (w, h) == (1344, 756)
names = ("morning", "midday", "evening", "night")
header = ['#pragma once', '#include <lvgl.h>', '#ifdef __cplusplus', 'extern "C" {', '#endif']
out = ['#include "forest_backgrounds.h"']
for i, name in enumerate(names):
    ox, oy = (i % 2) * 672, (i // 2) * 378
    # Portrait crop centered on the trunk. Labels lie outside the crop.
    panel = src.crop((ox, oy, ox + 672, oy + 378))
    # Remove the reference caption from the portion entering the portrait crop.
    panel.paste(ImageOps.flip(panel.crop((194, 38, 320, 76))), (194, 0))
    crop = panel.crop((194, 0, 478, 378))
    img = crop.resize((240, 320), Image.Resampling.NEAREST).quantize(colors=192)
    pal = img.getpalette()
    data = bytearray()
    for n in range(256):
        r,g,b = pal[n*3:n*3+3] if n*3+3 <= len(pal) else (0,0,0)
        data.extend((b,g,r,255))
    data.extend(img.tobytes())
    out.append(f'static const uint8_t {name}_data[] = {{')
    for p in range(0, len(data), 32):
        out.append('    ' + ','.join(f'0x{x:02x}' for x in data[p:p+32]) + ',')
    out.append('};')
    out.append(f'const lv_img_dsc_t grs_forest_{name} = {{ .header = {{ .cf = LV_IMG_CF_INDEXED_8BIT, .always_zero = 0, .reserved = 0, .w = 240, .h = 320 }}, .data_size = sizeof({name}_data), .data = {name}_data }};')
    header.append(f'extern const lv_img_dsc_t grs_forest_{name};')
header.extend(['#ifdef __cplusplus', '}', '#endif', ''])
ui = root / 'src/ui'
(ui / 'forest_backgrounds.h').write_text('\n'.join(header))
(ui / 'forest_backgrounds.c').write_text('\n'.join(out) + '\n')
