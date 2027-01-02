#!/usr/bin/env python3
"""Regenerate every Tele Dock app icon from assets/logo.png.

The logo is a white sailboat on an orange diagonal gradient
(#FC741E top-left -> #E62C1D bottom-right) inside a transparent-cornered
circle. Launcher masks (circle / squircle / rounded square) fill those
transparent corners with black on some phones, so every shipped icon is
full-bleed instead: the gradient covers the whole square and the boat
sits in the middle with a safe margin. No icon has a transparent or
black corner, whatever mask a launcher applies.

Outputs:
  assets/logo-fullbleed.png                     1024 master, boat 66% wide
  android adaptive foreground (boat only, transparent elsewhere, sized
    to the 66dp safe-zone circle of the 108dp adaptive canvas)
  android legacy mipmaps (full-bleed square, boat 66% wide)
  desktop PNGs + multi-size ICO (full-bleed square, boat 66% wide)

The adaptive background layer is the vector gradient in
android/app/src/main/res/drawable/ic_launcher_background.xml; keep its
colours in sync with GRADIENT_START / GRADIENT_END below.

Usage: python3 tools/make-icons.py   (from app/, needs Pillow + numpy)
"""

from pathlib import Path

import numpy as np
from PIL import Image

APP = Path(__file__).resolve().parent.parent
ASSETS = APP.parent / "assets"
RES = APP / "android" / "app" / "src" / "main" / "res"
DESKTOP_ICONS = APP / "desktop" / "src-tauri" / "icons"

GRADIENT_START = np.array([0xFC, 0x74, 0x1E], dtype=float)  # top-left
GRADIENT_END = np.array([0xE6, 0x2C, 0x1D], dtype=float)    # bottom-right
BOAT_SHADE = np.array([250.0, 249.0, 252.0])  # nominal boat white for unmixing
BOAT_WIDTH_FRACTION = 0.66  # boat width / icon width on full-bleed squares


def gradient(size: int) -> np.ndarray:
    """Diagonal gradient RGB array, start top-left, end bottom-right."""
    axis = np.linspace(0.0, 1.0, size)
    t = (axis[None, :] + axis[:, None]) / 2.0
    return GRADIENT_START + (GRADIENT_END - GRADIENT_START) * t[:, :, None]


def extract_boat() -> Image.Image:
    """Boat glyph with transparency, unmixed from the logo's gradient.

    Each logo pixel is alpha*boat + (1-alpha)*gradient; solving for alpha
    against the known gradient keeps the antialiased edges clean when the
    glyph is composited back over the same gradient at another size.
    """
    logo = np.array(Image.open(ASSETS / "logo.png").convert("RGBA")).astype(float)
    size = logo.shape[0]
    grad = gradient(size)
    opaque = logo[:, :, 3:4] / 255.0
    # RGB under the transparent corners already holds the gradient, but
    # only trust pixels the circle actually covers.
    diff = BOAT_SHADE - grad
    alpha = ((logo[:, :, :3] - grad) * diff).sum(2) / (diff * diff).sum(2)
    alpha = np.clip(alpha, 0.0, 1.0) * opaque[:, :, 0]
    # Keep the boat's own shading where it is solid; nominal white at edges.
    solid = alpha > 0.98
    rgb = np.where(solid[:, :, None], logo[:, :, :3], BOAT_SHADE)
    boat = np.dstack([rgb, alpha * 255.0]).astype(np.uint8)
    img = Image.fromarray(boat, "RGBA")
    return img.crop(img.getchannel("A").point(lambda a: 255 if a > 5 else 0).getbbox())


def boat_max_radius(boat: Image.Image) -> float:
    """Farthest solid boat pixel from the boat's bounding-box centre."""
    alpha = np.array(boat.getchannel("A")) > 128
    ys, xs = np.nonzero(alpha)
    cx, cy = boat.width / 2.0, boat.height / 2.0
    return float(np.hypot(xs - cx, ys - cy).max())


def place_boat(canvas_size: int, boat: Image.Image, boat_width: float) -> Image.Image:
    """Transparent canvas with the boat scaled to boat_width, centred."""
    scale = boat_width / boat.width
    resized = boat.resize(
        (round(boat.width * scale), round(boat.height * scale)), Image.LANCZOS
    )
    canvas = Image.new("RGBA", (canvas_size, canvas_size), (0, 0, 0, 0))
    canvas.alpha_composite(
        resized,
        ((canvas_size - resized.width) // 2, (canvas_size - resized.height) // 2),
    )
    return canvas


def full_bleed(size: int, boat: Image.Image) -> Image.Image:
    """Gradient square covering every pixel, boat centred on top."""
    base = Image.fromarray(
        np.dstack([gradient(size), np.full((size, size), 255.0)]).astype(np.uint8),
        "RGBA",
    )
    base.alpha_composite(place_boat(size, boat, size * BOAT_WIDTH_FRACTION))
    return base


def save(img: Image.Image, path: Path) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    img.save(path)
    print(f"{path.relative_to(APP.parent)}  {img.width}x{img.height}")


def main() -> None:
    boat = extract_boat()
    print(f"boat glyph {boat.width}x{boat.height}, max radius {boat_max_radius(boat):.0f}px")

    # 1024 master; every smaller full-bleed icon is a downscale of it so
    # the gradient and boat proportions are identical at all sizes.
    master = full_bleed(1024, boat)
    save(master, ASSETS / "logo-fullbleed.png")

    def scaled(size: int) -> Image.Image:
        return master.resize((size, size), Image.LANCZOS)

    # Android adaptive foreground: 432px canvas (108dp at xxxhdpi). The
    # guaranteed-visible safe zone is the central 66dp circle (264px), so
    # the boat's farthest pixel stays within a 130px radius of centre;
    # circle, squircle and square masks then never clip it.
    fg_width = 130.0 / boat_max_radius(boat) * boat.width
    save(place_boat(432, boat, fg_width), RES / "drawable-nodpi" / "ic_launcher_foreground.png")

    # Android legacy mipmaps (pre-adaptive launchers, round icon): the
    # whole square is gradient, so no mask can reveal a black corner.
    for density, size in [("mdpi", 48), ("hdpi", 72), ("xhdpi", 96),
                          ("xxhdpi", 144), ("xxxhdpi", 192)]:
        save(scaled(size), RES / f"mipmap-{density}" / "ic_launcher.png")
        save(scaled(size), RES / f"mipmap-{density}" / "ic_launcher_round.png")

    # Desktop (Tauri bundle + NSIS installer): same full-bleed square.
    save(scaled(512), DESKTOP_ICONS / "icon.png")
    save(scaled(256), DESKTOP_ICONS / "128x128@2x.png")
    save(scaled(128), DESKTOP_ICONS / "128x128.png")
    save(scaled(32), DESKTOP_ICONS / "32x32.png")
    ico_sizes = [(16, 16), (24, 24), (32, 32), (48, 48), (64, 64), (128, 128), (256, 256)]
    master.save(DESKTOP_ICONS / "icon.ico", sizes=ico_sizes)
    print(f"app/desktop/src-tauri/icons/icon.ico  sizes {ico_sizes}")


if __name__ == "__main__":
    main()
