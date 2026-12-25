#!/usr/bin/env python3
"""Generate the menu-bar F assets from the original brand logo.

Source : macos/swiftui/Resources/logo.png (256x256, original gradient F)
Method : tight-crop to the alpha bounding box, then uniform (aspect-
         preserving) Lanczos scale onto a square transparent canvas so
         the F occupies ~90% of the canvas width. No typesetting, no
         AI generation, no non-uniform stretch -- the F keeps the
         original proportions at menu-bar size (Yi 2026-12-25: the
         proof image showed a stretched, thin F; dedicated assets
         plus .aspectRatio(.fit) in code prevent recurrence).

Output (Yi 2026-12-25 decided monochrome: Mac menu bar is
monochrome by convention, like the Windows tray):
  MenuBarIconTemplate.png  black silhouette from the logo's alpha
                           channel; code marks it isTemplate so macOS
                           renders it black on light menu bars and
                           white on dark ones.

Run from macos/swiftui/:  python3 ci/make-menubar-icon.py
"""
from pathlib import Path

from PIL import Image

ROOT = Path(__file__).resolve().parent.parent
SRC = ROOT / "Resources" / "logo.png"
CANVAS = 72          # 18pt @4x; menu bar renders it at 18pt
FILL = 0.90          # F width as a fraction of the canvas


def placed(f: Image.Image) -> Image.Image:
    fw, fh = f.size
    target_w = round(CANVAS * FILL)
    target_h = round(target_w * fh / fw)  # uniform scale only
    f = f.resize((target_w, target_h), Image.LANCZOS)
    canvas = Image.new("RGBA", (CANVAS, CANVAS), (0, 0, 0, 0))
    canvas.alpha_composite(f, ((CANVAS - target_w) // 2,
                               (CANVAS - target_h) // 2))
    return canvas


def main() -> None:
    logo = Image.open(SRC).convert("RGBA")
    bbox = logo.getchannel("A").getbbox()
    assert bbox, "logo.png has no opaque pixels"
    f = logo.crop(bbox)
    fw, fh = f.size
    src_ratio = fw / fh
    print(f"source {SRC.name} {logo.size} alpha bbox {bbox} "
          f"F {fw}x{fh} ratio {src_ratio:.4f}")

    # Pure black silhouette, alpha from the original (antialiased
    # edges preserved); macOS recolors template images.
    alpha = f.getchannel("A")
    silhouette = Image.merge("RGBA", (Image.new("L", f.size, 0),
                                      Image.new("L", f.size, 0),
                                      Image.new("L", f.size, 0), alpha))
    template = placed(silhouette)

    for name, img in [("MenuBarIconTemplate.png", template)]:
        dst = ROOT / "Resources" / name
        img.save(dst, optimize=True)
        bb = img.getchannel("A").getbbox()
        ow, oh = bb[2] - bb[0], bb[3] - bb[1]
        out_ratio = ow / oh
        print(f"output {name} {CANVAS}x{CANVAS} alpha bbox {bb} "
              f"F {ow}x{oh} ratio {out_ratio:.4f} "
              f"fill {ow / CANVAS:.1%} ratio drift "
              f"{abs(out_ratio - src_ratio) / src_ratio:.2%}")
        assert abs(out_ratio - src_ratio) / src_ratio < 0.02, \
            "aspect drift >2%"


if __name__ == "__main__":
    main()
