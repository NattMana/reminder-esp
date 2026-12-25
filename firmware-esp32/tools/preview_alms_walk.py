"""Concept preview only. Does not change firmware assets."""
from pathlib import Path
from PIL import Image, ImageDraw
import random
import re

root = Path(__file__).resolve().parent.parent
out = root / "previews"
out.mkdir(exist_ok=True)
source = (root / "src/ui/pixel_art.c").read_text()
block = re.search(r"art_buddha_std_0\[\] = \{(.*?)\};", source, re.S).group(1)
raw = bytes.fromhex("".join(re.findall(r"0x([0-9a-f]{2})", block)))
sprite = Image.frombytes("P", (160, 276), raw[1024:])
sprite.putpalette(bytes(v for i in range(256) for v in (raw[4*i+2], raw[4*i+1], raw[4*i])))
sprite.info["transparency"] = bytes(raw[4*i+3] for i in range(256))
sprite = sprite.convert("RGBA").resize((54, 93), Image.Resampling.NEAREST)

def background(offset):
    im = Image.new("RGB", (120, 160), "#f4d6a4")
    d = ImageDraw.Draw(im)
    for y in range(75):
        t = y / 75
        d.line((0,y,119,y), fill=tuple(int(a*(1-t)+b*t) for a,b in zip((116,170,185),(255,218,158))))
    d.ellipse((87,24,103,40), fill="#ffe6a8")
    d.polygon([(0,66),(17,43),(31,55),(49,39),(72,60),(88,48),(119,61),(119,93),(0,93)], fill="#729d93")
    d.polygon([(0,74),(23,57),(42,69),(60,55),(86,70),(106,56),(119,67),(119,103),(0,103)], fill="#467a6a")
    d.rectangle((0,88,119,159), fill="#648747")
    d.polygon([(49,85),(69,85),(72,102),(119,142),(119,159),(0,159),(0,143),(42,105)], fill="#bc9664")
    d.polygon([(53,87),(64,87),(66,104),(111,159),(9,159),(48,108)], fill="#d6b17b")
    rng = random.Random(32)
    for _ in range(750):
        x,y = rng.randrange(120),rng.randrange(89,160)
        half = max(9, (y-82)*0.72)
        onpath = abs(x-58) < half
        colors = ("#c49c69","#e2bf8b","#b58d5d") if onpath else ("#76984d","#52783d","#89a456")
        d.rectangle((x,y,x+rng.randrange(1,4),y), fill=rng.choice(colors))
    for x,y,scale in [(-3,89,1),(12,92,.75),(110,93,1),(123,94,1.2)]:
        s=scale
        d.polygon([(x-3,y),(x-2,y-29*s),(x+2,y-32*s),(x+4,y),(x+8,y+2)],fill="#664b37")
        for dx,dy in [(-8,-35),(0,-43),(9,-34),(-1,-30)]:
            cx,cy=x+dx*s,y+dy*s
            d.ellipse((cx-12*s,cy-9*s,cx+12*s,cy+9*s),fill="#315d43")
            for _ in range(35):
                xx,yy=cx+rng.uniform(-10,10)*s,cy+rng.uniform(-7,7)*s
                d.rectangle((xx,yy,xx+2,yy+1),fill=rng.choice(("#477b47","#628f4c","#739d54")))
    return im

def lotus(d,x,y,small=False):
    k = .65 if small else 1
    def pts(points): return [(round(x+a*k),round(y+b*k)) for a,b in points]
    for points,col in [
        ([(-16,0),(-9,-3),(0,0),(11,-4),(16,0),(7,4),(-8,4)],"#39784b"),
        ([(-13,-7),(-6,-5),(0,0),(-8,0)],"#b64f79"),
        ([(13,-7),(6,-5),(0,0),(8,0)],"#b64f79"),
        ([(-9,-9),(-3,-6),(0,0),(-6,-2)],"#ef84a4"),
        ([(9,-9),(3,-6),(0,0),(6,-2)],"#ef84a4"),
        ([(-4,-8),(0,-12),(4,-8),(2,-2),(0,0),(-2,-2)],"#ffabc0"),
        ([(-8,0),(0,-3),(8,0),(3,3),(-3,3)],"#e96c98")]:
        d.polygon(pts(points),fill=col)

def frame(i):
    im = background(i)
    d = ImageDraw.Draw(im)
    x = [15,29,43,57][i]
    y = 44 + [0,1,0,1][i]
    # Previous steps remain visible behind the current foot.
    for j in range(i):
        lotus(d, x-13*(i-j)+28, 128, True)
    # Keep the original head, halo and robe. Remove the stationary lotus.
    body = sprite.crop((0,0,54,77))
    im.paste(body,(x,y),body)
    d = ImageDraw.Draw(im)
    # Alternating feet and a small alms bowl held at the waist.
    foot = 4 if i%2 else -3
    d.polygon([(x+23,y+74),(x+29,y+74),(x+29+foot,y+81),(x+22+foot,y+81)], fill="#c17c47")
    d.polygon([(x+29,y+74),(x+34,y+74),(x+35-foot,y+79),(x+29-foot,y+79)], fill="#e7a568")
    d.ellipse((x+19,y+49,x+36,y+59), fill="#392c33", outline="#1e2630")
    d.rectangle((x+20,y+49,x+35,y+50),fill="#ac8258")
    d.line((x+22,y+53,x+24,y+56),fill="#78616a",width=1)
    lotus(d,x+28, y+83)
    return im.resize((360,480),Image.Resampling.NEAREST)

frames = [frame(i) for i in range(4)]
sheet = Image.new("RGB",(4*360,480),"#18282a")
for i,im in enumerate(frames): sheet.paste(im,(i*360,0))
sheet.save(out / "alms_walk_concept.png")
frames[0].save(out / "alms_walk_concept.gif",save_all=True,append_images=frames[1:],duration=450,loop=0)
