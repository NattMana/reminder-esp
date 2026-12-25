"""Show existing sprite poses for review, without changing firmware."""
from pathlib import Path
from PIL import Image, ImageDraw, ImageFont, ImageOps
import re

root = Path(__file__).resolve().parent.parent
source = (root / "src/ui/pet_sprites.c").read_text()
ref = Image.open(root / "assets/forest_time_reference.png").convert("RGB")
panel = ref.crop((0, 0, 672, 378))
panel.paste(ImageOps.flip(panel.crop((194, 38, 320, 76))), (194, 0))
bg = panel.crop((194, 0, 478, 378)).resize((240, 320), Image.Resampling.NEAREST)
names = ["sit_idle_0", "trans_1", "trans_2", "std_idle_0"]
labels = ["นั่งสมาธิ", "เปลี่ยนท่า 1", "เปลี่ยนท่า 2", "ยืนสงบ"]
font = ImageFont.truetype("C:/Windows/Fonts/tahoma.ttf", 23)
sheet = Image.new("RGB", (4 * 300, 438), "#19252a")
draw = ImageDraw.Draw(sheet)
for i, name in enumerate(names):
    block = re.search(re.escape(f"grs_pet_{name}_map[] = {{") + "(.*?)" + re.escape("};"), source, re.S).group(1)
    raw = bytes.fromhex("".join(re.findall(r"0x([0-9a-f]{2})", block)))
    sprite = Image.frombytes("P", (72, 124), raw[1024:])
    sprite.putpalette(bytes(v for k in range(256) for v in (raw[4*k+2], raw[4*k+1], raw[4*k])))
    sprite.info["transparency"] = bytes(raw[4*k+3] for k in range(256))
    sprite = sprite.convert("RGBA").resize((108, 186), Image.Resampling.NEAREST)
    scene = bg.convert("RGBA")
    scene.alpha_composite(sprite, (66, 90))
    sheet.paste(scene.convert("RGB").resize((300, 400), Image.Resampling.NEAREST), (i*300, 38))
    draw.text((i*300+150, 19), labels[i], font=font, fill="white", anchor="mm")
sheet.save(root / "previews/idle_pose_options.png")
