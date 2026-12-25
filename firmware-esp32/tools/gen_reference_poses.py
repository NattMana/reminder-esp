"""Extract the four user-provided designs without redrawing them."""
from pathlib import Path
from PIL import Image, ImageDraw

root = Path(__file__).resolve().parent.parent
ref = Image.open(root / "assets/buddha_four_poses_reference.png").convert("RGB")
assert ref.size == (1152, 864)
out = root / "assets/reference_poses"
out.mkdir(exist_ok=True)
boxes = {
    "meditation": (150, 15, 425, 418),
    "standing": (760, 12, 970, 510),
    "blessing": (150, 452, 425, 845),
    "reclining": (626, 540, 1105, 812),
}
sizes = {"meditation": (108, 158), "standing": (78, 186),
         "blessing": (108, 154), "reclining": (210, 119)}
header = ['#pragma once', '#include <lvgl.h>', '#ifdef __cplusplus', 'extern "C" {', '#endif']
lines = ['#include "reference_poses.h"']
preview = Image.new("RGB", (840, 640), "#292d32")
for n, (name, box) in enumerate(boxes.items()):
    crop = ref.crop(box).convert("RGBA")
    pix = crop.load()
    for y in range(crop.height):
        for x in range(crop.width):
            r,g,b,_ = pix[x,y]
            # The charcoal field is cool and nearly neutral. The art is warm.
            label = name in ("meditation", "blessing") and x < 54 and y < 285
            if label or r - b < 10 or r < 57:
                pix[x,y] = (0,0,0,0)
    crop.save(out / f"{name}.png")
    w,h = sizes[name]
    small = crop.resize((w,h), Image.Resampling.NEAREST)
    # Reserve palette entry zero for transparency.
    rgb = small.convert("RGB").quantize(colors=255, method=Image.Quantize.MEDIANCUT)
    pal = rgb.getpalette()
    palette = bytearray((0,0,0,0))
    for i in range(255):
        r,g,b = pal[3*i:3*i+3] if 3*i+3 <= len(pal) else (0,0,0)
        palette.extend((b,g,r,255))
    alpha = small.getchannel("A").tobytes()
    indices = bytes(v+1 if a else 0 for v,a in zip(rgb.tobytes(), alpha))
    data = bytes(palette) + indices
    lines.append(f'static const uint8_t pose_{name}[] = {{')
    for offset in range(0,len(data),32):
        lines.append('    ' + ','.join(f'0x{x:02x}' for x in data[offset:offset+32]) + ',')
    lines.append('};')
    lines.append(f'const lv_img_dsc_t grs_pose_{name} = {{ .header = {{ .cf = LV_IMG_CF_INDEXED_8BIT, .always_zero = 0, .reserved = 0, .w = {w}, .h = {h} }}, .data_size = sizeof(pose_{name}), .data = pose_{name} }};')
    header.append(f'extern const lv_img_dsc_t grs_pose_{name};')
    tile = Image.new("RGBA",(210,320),"#292d32")
    tile.alpha_composite(small, ((210-w)//2,(320-h)//2))
    preview.paste(tile.convert("RGB").resize((420,320),Image.Resampling.NEAREST),((n%2)*420,(n//2)*320))
header.extend(['#ifdef __cplusplus', '}', '#endif', ''])
ui = root / "src/ui"
(ui / "reference_poses.h").write_text("\n".join(header))
(ui / "reference_poses.c").write_text("\n".join(lines) + "\n")
(root / "previews").mkdir(exist_ok=True)
preview.save(root / "previews/reference_poses_check.png")
