#!/usr/bin/env python3
"""Generate crisp 410x502 OLED assets, DIN Condensed digit sprites, and 244x298 preview for Edge Rails."""

from pathlib import Path
from PIL import Image, ImageDraw, ImageFont

ROOT = Path(__file__).resolve().parent
LUA_DIR = ROOT / "assets" / "lua"
LUA_DIR.mkdir(parents=True, exist_ok=True)

W, H = 410, 502
PREV_W, PREV_H = 244, 298


def load_font(candidates: list[str], size: int) -> ImageFont.FreeTypeFont:
    for path in candidates:
        if Path(path).exists():
            return ImageFont.truetype(path, size)
    return ImageFont.load_default()


COND_FONTS = [
    "/System/Library/Fonts/Supplemental/DIN Condensed Bold.ttf",
    "/System/Library/Fonts/Supplemental/Arial Narrow Bold.ttf",
    "/System/Library/Fonts/Supplemental/Arial Bold.ttf",
]
SANS_BOLD = [
    "/System/Library/Fonts/Supplemental/DIN Alternate Bold.ttf",
    "/System/Library/Fonts/Supplemental/Arial Bold.ttf",
]
SANS_REG = [
    "/System/Library/Fonts/Supplemental/Arial.ttf",
]


def draw_bg() -> Image.Image:
    im = Image.new("RGBA", (W, H), (0, 0, 0, 255))
    d = ImageDraw.Draw(im)

    # Left & Right perimeter rail tracks (x=26 and x=378, y=142..360)
    d.rounded_rectangle([26, 142, 32, 360], radius=3, fill=(24, 32, 38, 255))
    d.rounded_rectangle([378, 142, 384, 360], radius=3, fill=(24, 32, 38, 255))

    # Optically centered square colon between HH and MM
    d.rounded_rectangle([200, 186, 210, 199], radius=2, fill=(70, 82, 97, 255))
    d.rounded_rectangle([200, 225, 210, 238], radius=2, fill=(70, 82, 97, 255))

    # Mid telemetry vertical hairline dividers
    d.line([154, 318, 154, 368], fill=(30, 37, 47, 255), width=2)
    d.line([256, 318, 256, 368], fill=(30, 37, 47, 255), width=2)

    # Static micro-labels under telemetry values
    f_lbl = load_font(SANS_BOLD, 13)
    d.text((102, 364), "ПОГОДА", fill=(142, 180, 210, 255), font=f_lbl, anchor="mm")
    d.ellipse([174, 361, 180, 367], fill=(255, 59, 92, 255))
    d.text((210, 364), "ПУЛЬС", fill=(255, 59, 92, 255), font=f_lbl, anchor="mm")
    d.text((308, 364), "ШАГИ", fill=(21, 160, 240, 255), font=f_lbl, anchor="mm")

    # Bottom battery capsule pill
    d.rounded_rectangle([159, 420, 251, 448], radius=14, fill=(15, 21, 18, 255), outline=(30, 52, 39, 255), width=1)
    d.ellipse([175, 430, 183, 438], fill=(28, 215, 96, 255))

    im.save(LUA_DIR / "bg.png")
    return im


def generate_digits() -> dict[int, Image.Image]:
    f_dig = load_font(COND_FONTS, 156)
    digits: dict[int, Image.Image] = {}
    for n in range(10):
        img = Image.new("RGBA", (72, 148), (0, 0, 0, 255))
        d = ImageDraw.Draw(img)
        d.text((36, 86), str(n), fill=(255, 255, 255, 255), font=f_dig, anchor="mm")
        img.save(LUA_DIR / f"d{n}.png")
        digits[n] = img
    return digits


def generate_preview(bg: Image.Image, digits: dict[int, Image.Image]) -> None:
    prv = bg.copy()
    d = ImageDraw.Draw(prv)

    # Fill sample rails: 84% battery, 74% steps
    d.rounded_rectangle([26, 177, 32, 360], radius=3, fill=(28, 215, 96, 255))
    d.rounded_rectangle([378, 198, 384, 360], radius=3, fill=(21, 160, 240, 255))

    # Paste 09:41 digits
    prv.paste(digits[0], (46, 146))
    prv.paste(digits[9], (120, 146))
    prv.paste(digits[4], (218, 146))
    prv.paste(digits[1], (292, 146))

    f_dow = load_font(SANS_BOLD, 19)
    f_date = load_font(SANS_BOLD, 24)
    f_val = load_font(SANS_BOLD, 30)
    f_bat = load_font(SANS_BOLD, 17)

    d.text((205, 67), "ВОСКРЕСЕНЬЕ", fill=(139, 152, 168, 255), font=f_dow, anchor="mm")
    d.text((205, 98), "27 ДЕКАБРЯ", fill=(255, 255, 255, 255), font=f_date, anchor="mm")
    d.text((102, 336), "-3°", fill=(255, 255, 255, 255), font=f_val, anchor="mm")
    d.text((205, 336), "62", fill=(255, 255, 255, 255), font=f_val, anchor="mm")
    d.text((308, 336), "7 420", fill=(255, 255, 255, 255), font=f_val, anchor="mm")
    d.text((214, 434), "84%", fill=(28, 215, 96, 255), font=f_bat, anchor="mm")

    prv.resize((PREV_W, PREV_H), Image.Resampling.LANCZOS).save(ROOT / "preview.png")


if __name__ == "__main__":
    bg_im = draw_bg()
    digs = generate_digits()
    generate_preview(bg_im, digs)
    print("Generated bg.png, d0..d9.png, and preview.png")
