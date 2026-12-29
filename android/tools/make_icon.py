#!/usr/bin/env python3
"""Generate securechat v5 launcher icons (legacy PNG mipmaps)."""
from pathlib import Path
from PIL import Image, ImageDraw

ROOT = Path(__file__).resolve().parent.parent
S = 512


def gradient(size):
    img = Image.new("RGBA", (size, size))
    px = img.load()
    for y in range(size):
        for x in range(size):
            t = (x + y) / (2.0 * (size - 1))
            r = int(8 + (15 - 8) * t)
            g = int(24 + (88 - 24) * t)
            b = int(42 + (80 - 42) * t)
            px[x, y] = (r, g, b, 255)
    return img


def foreground(size):
    layer = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    d = ImageDraw.Draw(layer)
    s = size / 512.0

    def sc(*vals):
        return tuple(int(round(v * s)) for v in vals)

    # speech bubble shadow
    d.rounded_rectangle(sc(138, 134, 398, 348), radius=int(70 * s), fill=(0, 0, 0, 70))
    # bubble
    d.rounded_rectangle(sc(126, 118, 386, 332), radius=int(68 * s), fill=(241, 253, 250, 255))
    d.polygon([sc(170, 318)[:2], sc(160, 408)[:2], sc(240, 336)[:2]], fill=(241, 253, 250, 255))
    # padlock shackle
    lock = (12, 94, 86, 255)
    d.arc(sc(204, 168, 308, 276), 180, 360, fill=lock, width=int(24 * s))
    d.line([sc(206, 222)[:2], sc(206, 262)[:2]], fill=lock, width=int(24 * s))
    d.line([sc(306, 222)[:2], sc(306, 262)[:2]], fill=lock, width=int(24 * s))
    # padlock body
    d.rounded_rectangle(sc(176, 248, 336, 360), radius=int(28 * s), fill=lock)
    # keyhole
    mint = (153, 246, 228, 255)
    d.ellipse(sc(241, 278, 271, 308), fill=mint)
    d.polygon([sc(248, 300)[:2], sc(264, 300)[:2], sc(260, 332)[:2], sc(252, 332)[:2]], fill=mint)
    return layer


def render(size, round_icon):
    base = gradient(size)
    base.alpha_composite(foreground(size))
    mask = Image.new("L", (size, size), 0)
    m = ImageDraw.Draw(mask)
    if round_icon:
        m.ellipse((0, 0, size - 1, size - 1), fill=255)
    else:
        m.rounded_rectangle((0, 0, size - 1, size - 1), radius=int(size * 0.22), fill=255)
    out = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    out.paste(base, (0, 0), mask)
    return out


def main():
    sizes = {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}
    big_sq = render(512, False)
    big_rd = render(512, True)
    for dpi, px in sizes.items():
        d = ROOT / "app" / "res" / ("mipmap-" + dpi)
        d.mkdir(parents=True, exist_ok=True)
        big_sq.resize((px, px), Image.LANCZOS).save(d / "ic_launcher.png")
        big_rd.resize((px, px), Image.LANCZOS).save(d / "ic_launcher_round.png")
    print("icons written")


if __name__ == "__main__":
    main()
