"""Preview only. Reuse the original Buddha sprite and forest reference unchanged."""
from pathlib import Path
from PIL import Image, ImageOps
import math
import re

root = Path(__file__).resolve().parent.parent
out = root / "previews"
out.mkdir(exist_ok=True)
reference = Image.open(root / "assets/forest_time_reference.png").convert("RGB")
panel = reference.crop((0, 0, 672, 378))
panel.paste(ImageOps.flip(panel.crop((194, 38, 320, 76))), (194, 0))
bg = panel.crop((194, 0, 478, 378)).resize((240, 320), Image.Resampling.NEAREST)
source = (root / "src/ui/pixel_art.c").read_text()
block = re.search(r"art_buddha_std_0\[\] = \{(.*?)\};", source, re.S).group(1)
raw = bytes.fromhex("".join(re.findall(r"0x([0-9a-f]{2})", block)))
def decode_sprite(raw):
    sprite = Image.frombytes("P", (160, 276), raw[1024:])
    sprite.putpalette(bytes(v for i in range(256) for v in (raw[4*i+2], raw[4*i+1], raw[4*i])))
    sprite.info["transparency"] = bytes(raw[4*i+3] for i in range(256))
    return sprite.convert("RGBA")

sprites = [decode_sprite(raw)]
for n in range(1, 4):
    block = re.search(re.escape(f"art_buddha_std_{n}[] = {{") + "(.*?)" + re.escape("};"), source, re.S).group(1)
    sprites.append(decode_sprite(bytes.fromhex("".join(re.findall(r"0x([0-9a-f]{2})", block)))))
frames = []
for i in range(24):
    angle = 2 * math.pi * i / 24
    # The back of the ellipse passes behind the trunk.
    depth = math.sin(angle)
    x = round(120 + 79 * math.cos(angle))
    foot = round(244 + 35 * depth)
    height = round(62 + 16 * (depth + 1) / 2)
    figure = sprites[(0, 1, 0, 3, 0, 2)[i % 6]].resize(
        (round(height * 160 / 276), height), Image.Resampling.NEAREST)
    frame = bg.convert("RGBA")
    frame.alpha_composite(figure, (x - figure.width // 2, foot - height))
    if depth < -0.25:
        # Trunk occlusion is a concept mask for the rear arc.
        from PIL import ImageDraw
        mask = Image.new("L", bg.size)
        ImageDraw.Draw(mask).polygon([(105,91),(136,91),(141,155),(142,218),(157,239),
                                     (142,247),(101,247),(85,239),(98,219)], fill=255)
        frame.paste(bg, (0,0), mask)
    frames.append(frame.convert("RGB"))
frames[0].resize((480,640),Image.Resampling.NEAREST).save(
    out / "tree_walk_preview.gif", save_all=True,
    append_images=[f.resize((480,640),Image.Resampling.NEAREST) for f in frames[1:]],
    duration=200, loop=0)
sheet = Image.new("RGB",(480,640))
for j,i in enumerate((0,6,12,18)):
    sheet.paste(frames[i].resize((240,320),Image.Resampling.NEAREST),((j%2)*240,(j//2)*320))
sheet.save(out / "tree_walk_preview.png")
