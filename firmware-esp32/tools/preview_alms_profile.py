"""Side-profile pixel sprite concept. Preview only."""
from pathlib import Path
from PIL import Image, ImageDraw
from preview_alms_walk import background, lotus

out = Path(__file__).resolve().parent.parent / "previews"
ink = "#382728"
skin = "#d58b4e"
light = "#f1b477"
shade = "#a65b35"
robe = "#da651c"
gold = "#f89b2c"

def monk(step):
    im = Image.new("RGBA",(64,96))
    d = ImageDraw.Draw(im)
    def poly(p,c,edge=None): d.polygon(p,fill=c,outline=edge)
    # Halo and head silhouette in profile.
    d.ellipse((13,2,40,29), fill="#b97a2b", outline=ink)
    d.ellipse((15,4,38,27), fill="#f9cf66")
    d.arc((17,6,36,25),190,300,fill="#ffe59a",width=2)
    poly([(22,10),(29,8),(34,11),(35,16),(38,19),(35,20),(35,23),(31,26),(27,26),(27,30),(20,28),(23,23)],skin,ink)
    poly([(29,11),(33,12),(34,17),(36,19),(33,19),(33,23),(29,24),(27,20)],light)
    poly([(19,19),(19,12),(22,8),(27,7),(32,9),(34,12),(29,12),(26,16),(25,22),(22,24)],"#392a25",ink)
    poly([(22,9),(21,6),(24,3),(29,3),(31,7),(29,9)],"#392a25",ink)
    for x,y in [(24,6),(27,5),(23,11),(26,10),(21,15)]:
        d.rectangle((x,y,x+1,y),fill="#725039")
    d.ellipse((24,17,28,23),fill=skin,outline=shade)
    d.line((31,16,34,16),fill=ink)
    d.line((33,17,34,17),fill=ink)
    d.line((32,22,34,22),fill=shade)
    # Back foot and robe, then the forward foot.
    back = 0 if step == 0 else 5
    front = 0 if step == 0 else -5
    poly([(19,76),(26,76),(23+back,84),(17+back,88),(10+back,88),(11+back,85),(17+back,83)],shade,ink)
    poly([(33,76),(39,77),(43+front,85),(49+front,87),(49+front,89),(39+front,89),(35,85)],skin,ink)
    poly([(39+front,86),(44+front,87),(48+front,88),(40+front,88)],light)
    poly([(21,26),(27,26),(34,31),(37,43),(34,53),(37,64),(40,77),(36,82),(28,80),(22,83),(13,80),(15,66),(17,52),(15,40),(17,31)],robe,ink)
    poly([(20,29),(25,28),(20,43),(21,56),(17,74),(15,78),(18,57),(17,40)],"#a54217")
    poly([(26,29),(31,32),(28,45),(23,54),(22,70),(18,78),(22,56),(23,40)],gold)
    poly([(29,48),(34,50),(34,61),(38,77),(33,78),(29,67),(26,76),(22,79),(27,62)],"#b64b16")
    d.line([(31,54),(30,64),(34,75)],fill="#f99527",width=2)
    d.line([(20,62),(18,74),(17,78)],fill="#f99828",width=1)
    # Arm cradles the alms bowl.
    poly([(30,32),(34,34),(37,41),(41,44),(46,43),(48,45),(45,48),(38,49),(32,45),(28,39)],skin,ink)
    d.line([(32,35),(35,41),(40,46),(45,45)],fill=light,width=2)
    poly([(39,37),(52,37),(51,43),(48,46),(43,46),(40,43)],"#43353b",ink)
    d.line((39,37,52,37),fill="#c19559",width=2)
    d.line([(41,40),(42,42),(44,43)],fill="#79616a")
    return im

frames = []
for i in range(4):
    im = background(i)
    d = ImageDraw.Draw(im)
    x = 8 + i*13
    for j in range(i):
        lotus(d,x-(i-j)*13+27,139,True)
    lotus(d,x+30,139)
    sprite = monk(i%2)
    im.paste(sprite,(x,51+(i%2)),sprite)
    frames.append(im.resize((480,640),Image.Resampling.NEAREST))
sheet = Image.new("RGB",(960,640))
sheet.paste(frames[0],(0,0))
sheet.paste(frames[1],(480,0))
sheet.save(out / "alms_profile_v2.png")
frames[0].save(out / "alms_profile_v2.gif",save_all=True,append_images=frames[1:],duration=400,loop=0)
