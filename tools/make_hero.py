"""
Builds docs/screenshots/hero.png: five app screenshots in thin phone frames on black (2400x1056),
the same layout as the other apps' READMEs.

    python tools/make_hero.py [app-a.png app-b.png ...]
"""
import os
import sys

from PIL import Image, ImageDraw

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SHOTS = os.path.join(ROOT, "docs", "screenshots")
DEFAULT = ["app-home.png", "app-preview.png", "app-look.png", "app-photo.png", "app-settings.png"]

W, H = 2400, 1056
PHONE_H = 980
SS = 3  # supersampling for smooth corners


def phone(path, h):
    shot = Image.open(path).convert("RGB")
    w = round(shot.width * h / shot.height)
    bezel = 10
    fw, fh = w + 2 * bezel, h + 2 * bezel
    big = Image.new("RGBA", (fw * SS, fh * SS), (0, 0, 0, 0))
    d = ImageDraw.Draw(big)
    d.rounded_rectangle([0, 0, fw * SS - 1, fh * SS - 1], radius=52 * SS, fill=(20, 20, 20, 255), outline=(70, 70, 70, 255), width=3 * SS)
    mask = Image.new("L", (w * SS, h * SS), 0)
    ImageDraw.Draw(mask).rounded_rectangle([0, 0, w * SS - 1, h * SS - 1], radius=44 * SS, fill=255)
    big.paste(shot.resize((w * SS, h * SS), Image.LANCZOS), (bezel * SS, bezel * SS), mask)
    return big.resize((fw, fh), Image.LANCZOS)


def main():
    names = sys.argv[1:] or DEFAULT
    phones = [phone(os.path.join(SHOTS, n), PHONE_H - 20) for n in names]
    gap = (W - sum(p.width for p in phones)) / (len(phones) + 1)
    out = Image.new("RGB", (W, H), (0, 0, 0))
    x = gap
    for p in phones:
        out.paste(p, (round(x), (H - p.height) // 2), p)
        x += p.width + gap
    path = os.path.join(SHOTS, "hero.png")
    out.save(path, optimize=True)
    print("wrote", path)


if __name__ == "__main__":
    main()
