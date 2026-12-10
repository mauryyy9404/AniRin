"""Generate the Android launcher artwork from the shared AniRin wheel."""

from pathlib import Path

from PIL import Image, ImageDraw, ImageEnhance

ROOT = Path(__file__).resolve().parent.parent
RES = ROOT / "app" / "src" / "main" / "res"
NODPI = RES / "drawable-nodpi"
GRAPHITE = (19, 20, 27, 255)
DENSITIES = {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}


def centered(source: Image.Image, canvas: int, fraction: float) -> Image.Image:
    size = round(canvas * fraction)
    mark = source.resize((size, size), Image.Resampling.LANCZOS)
    result = Image.new("RGBA", (canvas, canvas))
    result.alpha_composite(mark, ((canvas - size) // 2, (canvas - size) // 2))
    return result


def tile(mark: Image.Image, size: int, round_icon: bool = False) -> Image.Image:
    background = Image.new("RGBA", mark.size, GRAPHITE)
    background.alpha_composite(mark)
    if round_icon:
        mask = Image.new("L", background.size)
        ImageDraw.Draw(mask).ellipse((0, 0, mask.width - 1, mask.height - 1), fill=255)
        background.putalpha(mask)
    return background.resize((size, size), Image.Resampling.LANCZOS)


def main() -> None:
    with Image.open(NODPI / "anirin_launch_wheel.png") as image:
        wheel = image.convert("RGBA")
    wheel = wheel.crop(wheel.getchannel("A").getbbox())
    alpha = wheel.getchannel("A")
    silver = ImageEnhance.Brightness(wheel.convert("RGB")).enhance(1.55).convert("RGBA")
    silver.putalpha(alpha)

    adaptive = centered(silver, 432, 66 / 108)
    adaptive.save(NODPI / "anirin_launcher.png", optimize=True)
    monochrome = Image.new("RGBA", adaptive.size, "white")
    monochrome.putalpha(adaptive.getchannel("A"))
    monochrome.save(NODPI / "anirin_launcher_mask.png", optimize=True)

    legacy = centered(silver, 768, 0.72)
    tile(legacy, 192).save(NODPI / "anirin_package_icon.png", optimize=True)
    for density, size in DENSITIES.items():
        for name, round_icon in (("ic_launcher", False), ("ic_launcher_round", True)):
            tile(legacy, size, round_icon).save(RES / f"mipmap-{density}" / f"{name}.png", optimize=True)

    tv = ROOT / "app" / "src" / "tv" / "res" / "drawable-nodpi"
    tile(legacy, 320).save(tv / "tv_launcher_icon.png", optimize=True)

    banner = Image.new("RGBA", (640, 360), GRAPHITE)
    banner.alpha_composite(silver.resize((152, 152), Image.Resampling.LANCZOS), (244, 50))
    with Image.open(NODPI / "anirin_header_wordmark.png") as wordmark:
        alpha = wordmark.convert("RGBA").getchannel("A")
        alpha = alpha.crop(alpha.getbbox())
    alpha.thumbnail((270, 54), Image.Resampling.LANCZOS)
    lettering = Image.new("RGBA", alpha.size, "white")
    lettering.putalpha(alpha)
    banner.alpha_composite(lettering, ((banner.width - lettering.width) // 2, 237))
    banner.resize((320, 180), Image.Resampling.LANCZOS).save(NODPI / "tv_banner_art.png", optimize=True)


if __name__ == "__main__":
    main()
