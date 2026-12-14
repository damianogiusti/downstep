#!/usr/bin/env python3
"""Turns the app renders into the site's screenshots (static/assets/screens), in both themes.

The renders come from ScreenRenderTest, at 2x (one dp is two pixels):

    ./gradlew :desktopApp:test --tests '*ScreenRenderTest*website*' -PwebsiteScreens=true
    python3 website/screens.py

Needs Pillow. The crops are boxes in dp of the 1280 dp wide window: if the layout of the player
changes, check them against the renders. Update the width and height in templates/home.html if a
size changes.

scripts/leak-check.sh also reads binary files, and a short denied term can turn up by chance in
the compressed bytes of an image. If it flags a screenshot, save that one at a slightly lower
quality (85 instead of 86) and run the check again.
"""

import sys
from pathlib import Path

from PIL import Image

ROOT = Path(__file__).resolve().parent
RENDERS = ROOT.parent / "desktopApp" / "build" / "website-screens"
OUT = ROOT / "static" / "assets" / "screens"

# Whole window: output name -> render name.
WHOLE = {"practice": "practice", "playlists": "playlists", "effects": "effects"}

# Parts of the player pane: output name -> (render name, left, top, right, bottom in dp).
CROPS = {
    "crop-loop": ("loop", 750, 130, 1265, 462.5),  # timeline, transport and the A-B loop card
    "crop-speedpitch": ("loop", 750, 466, 1265, 696),  # the speed and pitch cards
    "crop-stems": ("practice", 750, 236, 1265, 536),  # the Instruments card
}


def save(image: Image.Image, name: str) -> None:
    path = OUT / f"{name}.webp"
    image.convert("RGB").save(path, "WEBP", quality=86, method=6)
    print(f"{path.relative_to(ROOT)}: {image.width}x{image.height}")


def main() -> int:
    if not RENDERS.is_dir():
        print(f"No renders in {RENDERS}: run the ScreenRenderTest command in this file's docstring.", file=sys.stderr)
        return 1
    for theme in ("light", "dark"):
        for name, render in WHOLE.items():
            save(Image.open(RENDERS / f"{render}-{theme}.png"), f"{name}-{theme}")
        for name, (render, left, top, right, bottom) in CROPS.items():
            box = tuple(round(v * 2) for v in (left, top, right, bottom))
            save(Image.open(RENDERS / f"{render}-{theme}.png").crop(box), f"{name}-{theme}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
