#!/usr/bin/env python3
"""Render the text layer of the cast's lock-screen prompt (LockPrompt.java) into assets/lock_prompt/*.png.

The helper runs as a bare app_process, where Android's Typeface is never initialised and any drawText aborts the
process, so the words are drawn here once and shipped as images. Re-run after changing the wording; the PNGs are
committed so a normal build needs neither PIL nor the font. Layout units are for a 720x1600 frame (the helper scales).
Font: Cantarell (SIL OFL), GNOME's UI font.
"""
import os
from PIL import Image, ImageDraw, ImageFont

FONT = os.environ.get("FONT", "/usr/share/fonts/opentype/cantarell/Cantarell-VF.otf")
HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, "..", "..", "..", "assets", "lock_prompt")   # images live under assets/ (tools/scrub.sh)
W, H = 720, 1600
Y = H * 0.30   # same anchor as LockPrompt.draw


def font(size, weight):
    f = ImageFont.truetype(FONT, size)
    try:
        f.set_variation_by_axes([weight])
    except Exception:
        pass
    return f


def render(name, lines):
    im = Image.new("RGBA", (W, H), (0, 0, 0, 0))
    d = ImageDraw.Draw(im)
    for text, y, size, weight, rgb in lines:
        d.text((W / 2, y), text, font=font(size, weight), fill=rgb + (255,), anchor="ms")
    im.save(os.path.join(OUT, name), optimize=True)


TITLE = ("Phone is locked", Y + 190, 46, 700, (236, 236, 240))
FOOT = [("Android hides the PIN screen from screen sharing,", H * 0.86, 22, 400, (150, 150, 160)),
        ("so it is not shown here.", H * 0.86 + 32, 22, 400, (150, 150, 160))]
GREY = (170, 170, 180)
render("lock_prompt.png", [TITLE, ("Type your PIN on the keyboard,", Y + 260, 28, 400, GREY),
                           ("then press Enter", Y + 302, 28, 400, GREY)] + FOOT)
render("lock_prompt_checking.png", [TITLE, ("Checking…", Y + 260, 28, 400, GREY)] + FOOT)
AMBER = (255, 183, 77)
render("lock_prompt_numlock.png", [("Num Lock is off", Y + 480, 30, 700, AMBER),
                                   ("the number pad is not typing digits", Y + 518, 22, 400, AMBER)])
print("wrote", sorted(f for f in os.listdir(OUT) if f.endswith(".png")))
