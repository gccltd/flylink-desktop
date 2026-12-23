#!/usr/bin/env python3
"""Regenerate the bundled Noto Sans SC subset (v0.1.13).

The full variable font is 17.8 MB / 31k glyphs; the app ships a
subset instead: every character used in repo sources, ASCII +
Latin-1 + punctuation/fullwidth ranges, and the GB2312 level-1
hanzi set (3755 common characters, covering server/node/account
text). The wght variation axis is retained, so 400-900 weights
stay real glyphs. Characters outside the subset fall back to
the system font chain in FlinkFontFamily.kt instead of tofu.

Usage (needs the full font, e.g. from the Noto CJK release):
    pip install fonttools
    python3 tools/subset-font.py /path/to/NotoSansSC-VF-full.ttf

Writes app/src/desktopMain/resources/font/NotoSansSC-VF.ttf.
The font remains under the SIL OFL 1.1 (docs/licenses/
NOTO-SANS-SC-OFL.txt); subsetting is a permitted modification.
"""
import pathlib
import subprocess
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
OUT = ROOT / "app/src/desktopMain/resources/font/NotoSansSC-VF.ttf"


def subset_chars() -> str:
    chars = set()
    for path in ROOT.rglob("*"):
        if path.suffix in (".kt", ".kts", ".md", ".yml", ".ps1", ".go"):
            if "build" in path.parts or ".git" in path.parts:
                continue
            chars.update(path.read_text(encoding="utf-8", errors="ignore"))
    for lo, hi in [(0x20, 0x7F), (0xA0, 0x100), (0x2000, 0x2070),
                   (0x3000, 0x3040), (0xFF00, 0xFF66)]:
        chars.update(chr(c) for c in range(lo, hi))
    # GB2312 level-1 hanzi.
    for hi_byte in range(0xB0, 0xD8):
        for lo_byte in range(0xA1, 0xFF):
            try:
                ch = bytes([hi_byte, lo_byte]).decode("gb2312")
            except UnicodeDecodeError:
                continue
            if "\u4e00" <= ch <= "\u9fff":
                chars.add(ch)
    return "".join(sorted(chars))


def main() -> int:
    if len(sys.argv) != 2:
        print(__doc__)
        return 2
    text_file = ROOT / "tools" / ".subset-chars.txt"
    text_file.write_text(subset_chars(), encoding="utf-8")
    try:
        subprocess.run(
            [sys.executable, "-m", "fontTools.subset", sys.argv[1],
             f"--text-file={text_file}",
             f"--output-file={OUT}",
             "--layout-features=*", "--name-IDs=*",
             "--notdef-glyph", "--notdef-outline",
             "--recommended-glyphs"],
            check=True,
        )
    finally:
        text_file.unlink(missing_ok=True)
    print(f"wrote {OUT} ({OUT.stat().st_size} bytes)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
