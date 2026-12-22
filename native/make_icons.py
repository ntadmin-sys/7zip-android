#!/usr/bin/env python3
"""Turns the icons shipped inside the 7-Zip source tree into Android resources.

Sources (unmodified 7-Zip 25.01 project files):
  CPP/7zip/UI/FileManager/FM.ico        -> launcher icon
  CPP/7zip/UI/FileManager/*2.bmp        -> toolbar icons (Add/Extract/Test/...)
  CPP/7zip/UI/FileManager/7zipLogo.ico  -> header logo
  CPP/7zip/Archive/Icons/*.ico          -> per-format file icons
"""
import os
from PIL import Image

SRC = os.path.join(os.path.dirname(os.path.abspath(__file__)), "src", "CPP", "7zip")
RES = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "7zip-android", "app", "src", "main", "res")

DENSITIES = {"mdpi": 1.0, "hdpi": 1.5, "xhdpi": 2.0, "xxhdpi": 3.0, "xxxhdpi": 4.0}


def ensure(p):
    os.makedirs(p, exist_ok=True)
    return p


def load_ico(path):
    im = Image.open(path)
    im.size = max(im.ico.sizes())
    im.load()
    return im.convert("RGBA")


def load_bmp_transparent(path):
    im = Image.open(path).convert("RGBA")
    px = im.load()
    w, h = im.size
    for y in range(h):
        for x in range(w):
            r, g, b, a = px[x, y]
            if r > 240 and g < 20 and b > 240:      # 7-Zip uses magenta as the transparency key
                px[x, y] = (0, 0, 0, 0)
    return im


def upscale(im, size, resample=Image.LANCZOS):
    if im.size == (size, size):
        return im
    return im.resize((size, size), resample)


def main():
    fm = load_ico(os.path.join(SRC, "UI", "FileManager", "FM.ico"))
    logo = load_ico(os.path.join(SRC, "UI", "FileManager", "7zipLogo.ico"))

    # ---- launcher icons ---------------------------------------------------
    for d, s in DENSITIES.items():
        out = ensure(os.path.join(RES, "mipmap-" + d))
        px = int(48 * s)
        ic = upscale(fm, px)
        ic.save(os.path.join(out, "ic_launcher.png"))
        # round variant
        mask = Image.new("L", (px, px), 0)
        from PIL import ImageDraw
        ImageDraw.Draw(mask).ellipse((0, 0, px - 1, px - 1), fill=255)
        rnd = Image.new("RGBA", (px, px), (0, 0, 0, 0))
        rnd.paste(ic, (0, 0), mask)
        rnd.save(os.path.join(out, "ic_launcher_round.png"))

    # ---- adaptive icon foreground (108dp canvas, art in the inner 66dp) ----
    for d, s in DENSITIES.items():
        out = ensure(os.path.join(RES, "drawable-" + d))
        canvas_px = int(108 * s)
        art_px = int(64 * s)
        canvas = Image.new("RGBA", (canvas_px, canvas_px), (0, 0, 0, 0))
        art = upscale(fm, art_px)
        off = (canvas_px - art_px) // 2
        canvas.paste(art, (off, off), art)
        canvas.save(os.path.join(out, "ic_launcher_foreground.png"))

    # ---- header logo ------------------------------------------------------
    for d, s in DENSITIES.items():
        out = ensure(os.path.join(RES, "drawable-" + d))
        w = int(110 * s * 0.4)
        h = max(1, int(logo.size[1] * w / logo.size[0]))
        logo.resize((w, h), Image.LANCZOS).save(os.path.join(out, "logo_7zip.png"))

    # ---- toolbar icons (24dp) --------------------------------------------
    tools = ["Add2", "Extract2", "Test2", "Copy2", "Move2", "Delete2", "Info2"]
    for d, s in DENSITIES.items():
        out = ensure(os.path.join(RES, "drawable-" + d))
        for t in tools:
            im = load_bmp_transparent(os.path.join(SRC, "UI", "FileManager", t + ".bmp"))
            upscale(im, int(24 * s)).save(os.path.join(out, "ic_tool_%s.png" % t[:-1].lower()))

    # ---- per-format icons (32dp) ------------------------------------------
    icons = {
        "7z": "7z", "zip": "zip", "rar": "rar", "tar": "tar", "gz": "gz", "bz2": "bz2",
        "xz": "xz", "iso": "iso", "cab": "cab", "wim": "wim", "arj": "arj", "lzh": "lzh",
        "z": "z", "zst": "zst", "dmg": "dmg", "apfs": "apfs", "cpio": "cpio", "deb": "deb",
        "rpm": "rpm", "squashfs": "squashfs", "vhd": "vhd", "hfs": "hfs", "fat": "fat",
        "ntfs": "ntfs", "xar": "xar", "split": "split", "lzma": "lzma",
    }
    for d, s in DENSITIES.items():
        out = ensure(os.path.join(RES, "drawable-" + d))
        for name, f in icons.items():
            p = os.path.join(SRC, "Archive", "Icons", f + ".ico")
            if not os.path.exists(p):
                continue
            load_ico(p).resize((int(32 * s), int(32 * s)), Image.LANCZOS).save(
                os.path.join(out, "ic_arc_%s.png" % name))
    print("icons written to", os.path.abspath(RES))


if __name__ == "__main__":
    main()
