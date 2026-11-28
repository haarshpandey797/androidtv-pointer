#!/usr/bin/env python3
"""Generate the launcher icon and leanback banner so no binaries need to live in git."""
import os, sys
from PIL import Image, ImageDraw
res = sys.argv[1] if len(sys.argv) > 1 else "res"
def grad(w, h, c1, c2):
    img = Image.new("RGB", (w, h))
    for y in range(h):
        t = y / max(1, h - 1)
        img.paste(tuple(int(c1[i] + (c2[i] - c1[i]) * t) for i in range(3)), [0, y, w, y + 1])
    return img
def arrow(d, cx, cy, s):
    pts = [(cx, cy), (cx, cy+30*s), (cx+8.5*s, cy+22*s), (cx+14*s, cy+33*s),
           (cx+19*s, cy+30.5*s), (cx+13.5*s, cy+19.5*s), (cx+23*s, cy+19.5*s)]
    d.polygon(pts, fill=(0, 0, 0)); d.polygon(pts, fill=(255, 255, 255))
os.makedirs(os.path.join(res, "mipmap-xhdpi"), exist_ok=True)
os.makedirs(os.path.join(res, "drawable-nodpi"), exist_ok=True)
ic = grad(96, 96, (20, 8, 26), (130, 12, 32)); arrow(ImageDraw.Draw(ic), 34, 22, 1.7)
ic.save(os.path.join(res, "mipmap-xhdpi", "icon.png"))
bn = grad(320, 180, (18, 6, 24), (120, 10, 30)); arrow(ImageDraw.Draw(bn), 250, 60, 2.2)
bn.save(os.path.join(res, "drawable-nodpi", "banner.png"))
print("icons generated")
