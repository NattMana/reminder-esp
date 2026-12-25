"""Preview halo lighting behind the unchanged Buddha sprite."""
from pathlib import Path
from PIL import Image, ImageDraw, ImageFilter
import math
import re

root = Path(__file__).resolve().parent.parent
out = root / "previews"
out.mkdir(exist_ok=True)
ref = Image.open(root / "assets/forest_time_reference.png").convert("RGB")
from PIL import ImageOps
panel = ref.crop((0, 0, 672, 378))
panel.paste(ImageOps.flip(panel.crop((194, 38, 320, 76))), (194, 0))
bg = panel.crop((194, 0, 478, 378)).resize((240, 320), Image.Resampling.NEAREST)
source = (root / "src/ui/pixel_art.c").read_text()
block = re.search(re.escape("art_buddha_sit_0[] = {") + "(.*?)" + re.escape("};"), source, re.S).group(1)
raw = bytes.fromhex("".join(re.findall(r"0x([0-9a-f]{2})", block)))
sprite = Image.frombytes("P", (160, 276), raw[1024:])
sprite.putpalette(bytes(v for i in range(256) for v in (raw[4*i+2], raw[4*i+1], raw[4*i])))
sprite.info["transparency"] = bytes(raw[4*i+3] for i in range(256))
sprite = sprite.convert("RGBA").resize((108, 186), Image.Resampling.NEAREST)
position = (66, 90)
frames = []
for i in range(16):
    strength = (1 - math.cos(2 * math.pi * i / 16)) / 2
    glow = Image.new("L", bg.size)
    d = ImageDraw.Draw(glow)
    # The glow sits behind the original sprite, leaving its pixels untouched.
    radius = 24 + round(5 * strength)
    cx, cy = 120, 141
    d.ellipse((cx-radius, cy-radius, cx+radius, cy+radius), fill=round(30+55*strength))
    glow = glow.filter(ImageFilter.GaussianBlur(4))
    scene = Image.composite(Image.new("RGB",bg.size,"#ffd36b"),bg,glow).convert("RGBA")
    scene.alpha_composite(sprite, position)
    # Small glints outside the lotus, sparingly.
    if 5 <= i <= 9:
        d = ImageDraw.Draw(scene)
        for x,y in [(82,259),(155,251)]:
            d.line((x-1,y,x+1,y),fill="#ffd77a")
            d.line((x,y-1,x,y+1),fill="#ffd77a")
    frames.append(scene.convert("RGB").resize((480,640),Image.Resampling.NEAREST))
frames[0].save(out / "halo_idle_preview.gif",save_all=True,append_images=frames[1:],duration=250,loop=0)
frames[8].save(out / "halo_idle_still.png")
