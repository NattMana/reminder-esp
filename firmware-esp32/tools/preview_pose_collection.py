"""Six separate pose concepts using the original head and lotus."""
from pathlib import Path
from PIL import Image, ImageDraw, ImageFont, ImageOps
import re

root = Path(__file__).resolve().parent.parent
source = (root / "src/ui/pet_sprites.c").read_text()
block = re.search(re.escape("grs_pet_sit_idle_0_map[] = {") + "(.*?)" + re.escape("};"), source, re.S).group(1)
raw = bytes.fromhex("".join(re.findall(r"0x([0-9a-f]{2})", block)))
base = Image.frombytes("P", (72,124), raw[1024:])
base.putpalette(bytes(v for i in range(256) for v in (raw[4*i+2],raw[4*i+1],raw[4*i])))
base.info["transparency"] = bytes(raw[4*i+3] for i in range(256))
base = base.convert("RGBA").resize((50,86),Image.Resampling.NEAREST)
ref = Image.open(root / "assets/forest_time_reference.png").convert("RGB")
panel = ref.crop((0,0,672,378))
panel.paste(ImageOps.flip(panel.crop((194,38,320,76))),(194,0))
bg = panel.crop((194,0,478,378)).resize((240,320),Image.Resampling.NEAREST).convert("RGBA")
ink, skin, light, shade = "#39272a","#db9257","#f4b477","#a65c37"
robe, bright, deep = "#df6b1d","#f69929","#ac4817"

def make_pose(n):
    im = base.copy()
    d = ImageDraw.Draw(im)
    d.rectangle((10,40,39,61),fill=(0,0,0,0))
    def poly(p,c,e=None): d.polygon(p,fill=c,outline=e)
    def arm(p): poly(p,skin,ink)
    def hand(p): poly(p,light,shade)
    poly([(20,39),(28,39),(34,42),(38,49),(38,59),(34,64),(16,64),(11,59),(12,48),(15,43)],robe,ink)
    poly([(20,40),(25,40),(22,47),(18,52),(16,60),(13,58),(14,47)],skin,ink)
    poly([(27,40),(32,42),(29,50),(22,58),(18,62),(16,60),(22,52)],bright)
    poly([(33,43),(36,48),(34,54),(29,60),(22,63),(28,54)],deep)
    d.line([(31,44),(27,51),(21,57)],fill=bright,width=2)
    if n == 0:  # Earth-touching
        arm([(14,47),(18,48),(17,56),(15,63),(15,68),(12,70),(11,67),(12,58)])
        hand([(12,65),(15,65),(15,69),(13,72),(11,71)])
        arm([(35,51),(38,54),(36,60),(29,63),(24,62),(25,60),(32,58)])
        hand([(25,60),(29,60),(29,62),(24,63),(21,62)])
    elif n == 1:  # Raised open palm
        arm([(14,47),(17,49),(17,55),(14,58),(11,55),(10,48),(12,45)])
        hand([(10,48),(9,44),(9,40),(10,39),(11,44),(11,38),(12,38),(13,44),(14,40),(15,41),(15,47),(13,50)])
        arm([(35,50),(38,54),(35,60),(28,63),(24,62),(25,60),(32,58)])
    elif n == 2:  # Lowered open palm
        arm([(14,47),(17,49),(16,56),(13,60),(9,60),(9,57),(12,53)])
        hand([(9,56),(12,57),(12,60),(9,63),(6,63),(6,61),(8,60)])
        arm([(35,50),(38,54),(35,60),(28,63),(24,62),(25,60),(32,58)])
    elif n == 3:  # Prayer
        arm([(14,47),(18,49),(18,55),(22,54),(24,50),(26,51),(24,57),(18,60),(14,58)])
        arm([(35,48),(38,52),(36,58),(31,60),(26,56),(25,52),(27,51),(30,55),(34,55)])
        hand([(23,52),(23,47),(24,44),(25,44),(25,50),(26,44),(27,45),(27,52),(25,55)])
    elif n == 4:  # Lotus held in hand
        arm([(14,48),(17,50),(18,57),(23,59),(23,62),(17,61),(13,57)])
        arm([(35,49),(38,53),(36,58),(31,58),(29,53),(31,51),(34,54)])
        hand([(29,53),(28,50),(30,48),(32,49),(33,52),(31,54)])
        d.line([(30,51),(31,44),(32,40)],fill="#43864b",width=1)
        poly([(28,40),(30,42),(32,43),(35,41),(36,38),(33,39),(32,36),(30,39)],"#ed80a5","#ad486d")
        d.point((32,39),fill="#ffc2d2")
    else:  # Alms bowl held with both hands
        arm([(14,48),(17,50),(18,57),(23,59),(24,62),(17,61),(13,57)])
        arm([(35,49),(38,53),(36,59),(30,62),(27,60),(32,56)])
        poly([(19,53),(31,53),(30,58),(27,60),(23,60),(20,58)],"#47343a",ink)
        d.line((19,53,31,53),fill="#b58a50",width=1)
        hand([(17,57),(20,57),(23,60),(22,62),(19,61)])
        hand([(32,57),(34,57),(32,61),(29,62),(28,60)])
    return im

labels = ["1. ปางมารวิชัย", "2. ปางประทานอภัย", "3. ปางประทานพร",
          "4. ประนมมือ", "5. ถือดอกบัว", "6. อุ้มบาตร"]
font = ImageFont.truetype("C:/Windows/Fonts/tahoma.ttf",24)
sheet = Image.new("RGB",(900,888),"#19252a")
draw = ImageDraw.Draw(sheet)
for i,label in enumerate(labels):
    scene = bg.copy()
    scene.alpha_composite(make_pose(i).resize((108,186),Image.Resampling.NEAREST),(66,90))
    x,y = (i%3)*300,(i//3)*444
    sheet.paste(scene.convert("RGB").resize((300,400),Image.Resampling.NEAREST),(x,y+44))
    draw.text((x+150,y+22),label,font=font,fill="white",anchor="mm")
sheet.save(root / "previews/pose_collection.png")
