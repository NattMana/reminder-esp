"""Create smaller display copies without changing the original Buddha frames."""
from pathlib import Path
import re
from PIL import Image

root = Path(__file__).resolve().parent.parent
ui = root / "src/ui"
source = (ui / "pixel_art.c").read_text()
header = ['#pragma once', '#include <lvgl.h>', '#ifdef __cplusplus',
          'extern "C" {', '#endif']
output = ['#include "scene_art.h"']

def breathing_lift(image, pose, pixels):
    """Lift the original upper body as a unit; keep the lotus anchored."""
    result = image.copy()
    start, end = (22, 128) if pose == "sit" else (2, 117)
    shoulder = 91 if pose == "sit" else 59
    head = image.crop((0, start, image.width, shoulder))
    torso = image.crop((0, shoulder, image.width, end))
    result.paste(0, (0, start, image.width, end))
    result.paste(head, (0, start - pixels))
    torso = torso.resize((image.width, end - shoulder + pixels), Image.Resampling.NEAREST)
    result.paste(torso, (0, shoulder - pixels))
    return result

for pose in ("sit", "std"):
    for frame in range(4):
        name = f"buddha_{pose}_{frame}"
        base_name = f"buddha_{pose}_0" if frame in (1, 3) else name
        block = re.search(rf"art_{base_name}\[\] = \{{(.*?)\}};", source, re.S).group(1)
        raw = bytes.fromhex("".join(re.findall(r"0x([0-9a-f]{2})", block)))
        image = Image.frombytes("P", (160, 276), raw[1024:])
        image = image.resize((108, 186), Image.Resampling.NEAREST)
        if frame in (1, 3):
            image = breathing_lift(image, pose, 1 if frame == 1 else 2)
        data = raw[:1024] + image.tobytes()
        output.append(f"static const uint8_t scene_{name}[] = {{")
        for offset in range(0, len(data), 32):
            output.append("    " + ",".join(f"0x{x:02x}" for x in data[offset:offset+32]) + ",")
        output.append("};")
        output.append(f"const lv_img_dsc_t grs_scene_{name} = {{ .header = {{ .cf = LV_IMG_CF_INDEXED_8BIT, .always_zero = 0, .reserved = 0, .w = 108, .h = 186 }}, .data_size = sizeof(scene_{name}), .data = scene_{name} }};")
        header.append(f"extern const lv_img_dsc_t grs_scene_{name};")
header.extend(['#ifdef __cplusplus', '}', '#endif', ''])
(ui / "scene_art.h").write_text("\n".join(header))
(ui / "scene_art.c").write_text("\n".join(output) + "\n")
