"""Separate teaching-pose concept. Never writes firmware assets."""
from pathlib import Path
from PIL import Image, ImageDraw, ImageOps
import re

root = Path(__file__).resolve().parent.parent
source = (root / "src/ui/pet_sprites.c").read_text()
block = re.search(re.escape("grs_pet_sit_idle_0_map[] = {") + "(.*?)" + re.escape("};"), source, re.S).group(1)
raw = bytes.fromhex("".join(re.findall(r"0x([0-9a-f]{2})", block)))
base = Image.frombytes("P", (72, 124), raw[1024:])
base.putpalette(bytes(v for i in range(256) for v in (raw[4*i+2], raw[4*i+1], raw[4*i])))
base.info["transparency"] = bytes(raw[4*i+3] for i in range(256))
base = base.convert("RGBA").resize((50, 86), Image.Resampling.NEAREST)
pose = base.copy()
d = ImageDraw.Draw(pose)
# Keep the original head, halo, crossed legs and lotus.
d.rectangle((10,40,39,61), fill=(0,0,0,0))
ink, skin, light, shade = "#39272a", "#db9257", "#f4b477", "#a65c37"
robe, bright, deep = "#df6b1d", "#f69929", "#ac4817"
def poly(points, fill, edge=None):
    d.polygon(points, fill=fill, outline=edge)
poly([(20,39),(28,39),(34,42),(38,49),(38,59),(34,64),(16,64),(11,59),(12,48),(15,43)],robe,ink)
poly([(20,40),(25,40),(22,47),(18,52),(16,60),(13,58),(14,47)],skin,ink)
poly([(27,40),(32,42),(29,50),(22,58),(18,62),(16,60),(22,52)],bright)
poly([(33,43),(36,48),(34,54),(29,60),(22,63),(28,54)],deep)
d.line([(31,44),(27,51),(21,57)],fill=bright,width=2)
# Forearms rise toward the chest, hands meet in the teaching gesture.
poly([(13,49),(16,50),(17,55),(20,54),(23,49),(25,48),(26,50),(23,56),(18,60),(14,59),(12,56)],skin,ink)
d.line([(14,52),(15,56),(18,57),(22,53)],fill=light,width=1)
poly([(35,49),(38,52),(37,58),(34,60),(29,57),(25,54),(24,52),(26,51),(31,54),(34,55)],skin,ink)
d.line([(35,54),(33,57),(29,55)],fill=light,width=1)
poly([(22,51),(21,49),(22,46),(24,45),(25,46),(24,48),(26,48),(27,50),(25,52)],light,shade)
poly([(27,53),(26,51),(27,49),(29,48),(30,49),(29,51),(30,52),(29,54)],skin,shade)
d.point((24,47),fill=ink)
ref = Image.open(root / "assets/forest_time_reference.png").convert("RGB")
panel = ref.crop((0,0,672,378))
panel.paste(ImageOps.flip(panel.crop((194,38,320,76))),(194,0))
bg = panel.crop((194,0,478,378)).resize((240,320),Image.Resampling.NEAREST).convert("RGBA")
sprite = pose.resize((108,186),Image.Resampling.NEAREST)
bg.alpha_composite(sprite,(66,90))
bg.convert("RGB").resize((480,640),Image.Resampling.NEAREST).save(root / "previews/teaching_pose_concept.png")
