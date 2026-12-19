#!/usr/bin/env python3
"""Build a synthetic YOLO-pose dataset for document-corner detection.

One class ("document"), 4 keypoints = page corners in canonical order TL, TR, BR, BL
(ordered geometrically per image, see order_corners). Visibility: 2 = in frame, 1 = in frame
but covered by a finger, 0 = outside the frame (coordinates clamped to [0, 1]).

Sources (each optional; the build still works with none of them):
  documents   : FUNSD scans (URL + sha256), DocLayNet v1.2 pages (Hugging Face parquet), procedural pages
  backgrounds : COCO val2017 photos (URL + size + zip CRC), procedural surfaces
  fonts       : a few OFL Google Fonts (pinned commit + sha256), plus whatever the system has
  real photos : SmartDoc 2015 challenge 1 frames (URL + sha256), split by BACKGROUND so no scene is in both:
                --real-val-bgs (default background04,background05) -> val_real (~--smartdoc frames),
                the other 3 backgrounds -> train (~--smartdoc-train frames, photometric augmentation only).
                The same 6 documents appear in both, so val_real is optimistic for unseen documents.
                Plus your own photos (--own-photos) -> val_real.

Usage:
  python make_dataset.py --out data --train 30000 --val 2000            # full build
  python make_dataset.py --out /tmp/t --train 50 --val 10 --no-download --preview 8 /tmp/prev   # smoke test
"""
import argparse
import csv
import gzip
import hashlib
import io
import json
import math
import os
import sys
import tarfile
import urllib.request
import zipfile
from functools import lru_cache
from multiprocessing import Pool
from pathlib import Path

import cv2
import numpy as np
from PIL import Image, ImageDraw, ImageFont

FUNSD = ("https://guillaumejaume.github.io/FUNSD/dataset.zip",
         "c31735649e4f441bcbb4fd0f379574f7520b42286e80b01d80b445649d54761f")
COCO_VAL = ("http://images.cocodataset.org/zips/val2017.zip", 815585330)  # COCO publishes no checksum: size + zip CRC
SMARTDOC = ("https://github.com/jchazalon/smartdoc15-ch1-dataset/releases/download/v2.0.0/frames.tar.gz",
            "3acb8be143fc86c507d90d298097cba762e91a3abf7e2d35ccd5303e13a79eae")
DOCLAYNET = "docling-project/DocLayNet-v1.2"
FONT_BASE = "https://raw.githubusercontent.com/google/fonts/f8656d9819bfc7754f09a597410c58825a5efcfc/"
FONTS = {  # path -> (sha256, kind)
    "ofl/indieflower/IndieFlower-Regular.ttf": ("ccc94b22b156e9c5dfe50fd051f01b097600b252c24473e624bb43a143140a94", "hand"),
    "ofl/kalam/Kalam-Regular.ttf": ("57cecb63d4608019371954274ae1d8c397764debd5b19d4a33c1efa4dc923c0b", "hand"),
    "ofl/caveat/Caveat%5Bwght%5D.ttf": ("0bdb6b660482d31531b3945849fba5916b3ef8695da7024a9e6b9ee3c4157988", "hand"),
    "ofl/merriweather/Merriweather%5Bopsz,wdth,wght%5D.ttf": ("d0ed0e359e396af7ad05e73dffd11a3a4c326ea0d0283c56bd9361cb2cc86a96", "text"),
    "ofl/opensans/OpenSans%5Bwdth,wght%5D.ttf": ("36643644f318a812aab2d2ed3bb98f8cf0872527f835fe9398d95fe6b9adb878", "text"),
    "ofl/inconsolata/Inconsolata%5Bwdth,wght%5D.ttf": ("23ded25b447074d00659392bf9b1123d89df55cb07b0ad9bfef3366d199b5fcb", "mono"),
}
LICENCES = {
    "funsd": "FUNSD: non-commercial research and educational use (guillaumejaume.github.io/FUNSD)",
    "doclaynet": "DocLayNet v1.2: CDLA-Permissive-1.0",
    "coco": "COCO val2017 images: Flickr images under their own CC licences; annotations CC-BY-4.0",
    "smartdoc": "SmartDoc 2015 challenge 1: CC-BY-4.0",
    "fonts": "Google Fonts: SIL Open Font License 1.1",
}
SPLIT_ID = {"train": 0, "val": 1}
SRC = {}  # filled per worker by _init


# ---------------------------------------------------------------- geometry (shared with docs/docscan.md)

def order_corners(pts):
    """Canonical corner order TL, TR, BR, BL: clockwise on screen (y down), starting at the smallest x+y."""
    pts = np.asarray(pts, dtype=np.float64)
    c = pts.mean(0)
    p = pts[np.argsort(np.arctan2(pts[:, 1] - c[1], pts[:, 0] - c[0]))]
    return np.roll(p, -int(np.argmin(p[:, 0] + p[:, 1])), axis=0)


def poly_area(p):
    x, y = p[:, 0], p[:, 1]
    return 0.5 * abs(np.dot(x, np.roll(y, -1)) - np.dot(y, np.roll(x, -1)))


def clip_poly(p, w, h):
    """Sutherland-Hodgman clip of a polygon to the frame [0,w]x[0,h]."""
    out = [tuple(q) for q in p]
    for axis, lim, keep_less in ((0, 0, False), (0, w, True), (1, 0, False), (1, h, True)):
        inp, out = out, []
        if not inp:
            break
        for i, cur in enumerate(inp):
            prev = inp[i - 1]
            cin = cur[axis] <= lim if keep_less else cur[axis] >= lim
            pin = prev[axis] <= lim if keep_less else prev[axis] >= lim
            if cin != pin:
                t = (lim - prev[axis]) / (cur[axis] - prev[axis])
                out.append(tuple(prev[k] + t * (cur[k] - prev[k]) for k in range(2)))
            if cin:
                out.append(cur)
    return np.array(out) if len(out) >= 3 else np.zeros((0, 2))


def camera_quad(rng, aspect):
    """Project a page (width 1, height aspect) seen by a tilted phone camera. Returns 4 points in page order."""
    rz, rx, ry = np.radians([rng.uniform(-40, 40), np.clip(rng.normal(0, 18), -55, 55), np.clip(rng.normal(0, 18), -55, 55)])
    Rz = np.array([[math.cos(rz), -math.sin(rz), 0], [math.sin(rz), math.cos(rz), 0], [0, 0, 1]])
    Rx = np.array([[1, 0, 0], [0, math.cos(rx), -math.sin(rx)], [0, math.sin(rx), math.cos(rx)]])
    Ry = np.array([[math.cos(ry), 0, math.sin(ry)], [0, 1, 0], [-math.sin(ry), 0, math.cos(ry)]])
    pts = np.array([[-.5, -aspect / 2, 0], [.5, -aspect / 2, 0], [.5, aspect / 2, 0], [-.5, aspect / 2, 0]])
    p = pts @ (Rz @ Ry @ Rx).T
    p[:, 2] += rng.uniform(1.1, 3.0) * max(1.0, aspect)  # >1.0 keeps z > 0 at 55 deg
    return p[:, :2] / p[:, 2:3]


def place_quad(rng, q, W, H, cut):
    """Scale the quad to fill 15-100% of the frame and position it. cut=k pushes exactly k corners outside."""
    q = q - q.mean(0)
    q *= math.sqrt(rng.uniform(0.15, 1.0) * W * H / max(poly_area(q), 1e-9))
    if cut:
        for _ in range(60):
            t = np.array([rng.uniform(-0.05, 1.05) * W, rng.uniform(-0.05, 1.05) * H])
            p = q + t
            out = ((p[:, 0] < 0) | (p[:, 0] >= W) | (p[:, 1] < 0) | (p[:, 1] >= H)).sum()
            if out == cut and poly_area(clip_poly(p, W, h=H)) >= 0.5 * poly_area(p):
                return p
    span = q.max(0) - q.min(0)
    q *= min(1.0, 0.98 * W / span[0], 0.98 * H / span[1])
    lo, hi = -q.min(0), np.array([W, H]) - q.max(0)
    return q + rng.uniform(lo, hi)


# ---------------------------------------------------------------- downloads

def _fetch(url, dest, sha256=None, size=None):
    dest = Path(dest)
    ok = dest.with_name(dest.name + ".ok")
    if dest.exists() and ok.exists():
        return dest
    dest.parent.mkdir(parents=True, exist_ok=True)
    tmp = dest.with_name(dest.name + ".part")
    print(f"  downloading {url}", flush=True)
    h = hashlib.sha256()
    req = urllib.request.Request(url, headers={"User-Agent": "docscan-dataset/1.0"})
    with urllib.request.urlopen(req, timeout=60) as r, open(tmp, "wb") as f:
        while chunk := r.read(1 << 20):
            h.update(chunk)
            f.write(chunk)
    if sha256 and h.hexdigest() != sha256:
        tmp.unlink()
        raise RuntimeError(f"checksum mismatch for {url}")
    if size and tmp.stat().st_size != size:
        tmp.unlink()
        raise RuntimeError(f"size mismatch for {url}")
    tmp.rename(dest)
    ok.write_text(h.hexdigest())
    return dest


def get_funsd(cache):
    d = cache / "funsd"
    if not (d / ".done").exists():
        z = _fetch(FUNSD[0], cache / "dl" / "funsd.zip", sha256=FUNSD[1])
        d.mkdir(parents=True, exist_ok=True)
        with zipfile.ZipFile(z) as zf:
            for n in zf.namelist():
                if n.endswith(".png") and "__MACOSX" not in n:
                    (d / Path(n).name).write_bytes(zf.read(n))
        (d / ".done").touch()
    return sorted(d.glob("*.png"))


def get_doclaynet(cache, n, shards=12):
    d = cache / "doclaynet"
    if not (d / ".done").exists():
        import pyarrow.parquet as pq
        from huggingface_hub import HfFileSystem
        fs = HfFileSystem()
        files = sorted(fs.glob(f"datasets/{DOCLAYNET}/data/train-*.parquet"))
        files = files[:: max(1, len(files) // shards)][:shards]  # spread over collections
        d.mkdir(parents=True, exist_ok=True)
        k = 0
        for f in files:
            print(f"  DocLayNet {f.rsplit('/', 1)[-1]}", flush=True)
            got = 0
            with fs.open(f) as fh:
                for batch in pq.ParquetFile(fh).iter_batches(batch_size=32, columns=["image"]):
                    for img in batch.column("image").to_pylist():
                        (d / f"dln_{k:05d}.jpg").write_bytes(img["bytes"])
                        k, got = k + 1, got + 1
                    if got >= n // len(files):
                        break
        (d / ".done").touch()
    return sorted(d.glob("*.jpg"))


def get_coco(cache):
    d = cache / "coco"
    if not (d / ".done").exists():
        z = _fetch(COCO_VAL[0], cache / "dl" / "val2017.zip", size=COCO_VAL[1])
        d.mkdir(parents=True, exist_ok=True)
        with zipfile.ZipFile(z) as zf:  # reading verifies each member's CRC
            for n in zf.namelist():
                if n.endswith(".jpg"):
                    (d / Path(n).name).write_bytes(zf.read(n))
        (d / ".done").touch()
    return sorted(d.glob("*.jpg"))


def get_fonts(cache):
    out = {"hand": [], "text": [], "mono": []}
    for p, (sha, kind) in FONTS.items():
        try:
            out[kind].append(str(_fetch(FONT_BASE + p, cache / "fonts" / Path(p).name.replace("%5B", "[").replace("%5D", "]"), sha256=sha)))
        except Exception as e:
            print(f"  font skipped ({e})")
    return out


def has_latin(path):
    """Reject fonts that draw Latin letters as identical boxes (symbol / non-Latin fonts)."""
    try:
        f = ImageFont.truetype(path, 24)
        a, o = f.getmask("a"), f.getmask("o")
        return a.getbbox() is not None and bytes(a) != bytes(o)
    except Exception:
        return False


def system_fonts():
    out = {"hand": [], "text": [], "mono": []}
    for root in ("/usr/share/fonts", "/System/Library/Fonts/Supplemental", "/Library/Fonts"):
        for f in sorted(Path(root).rglob("*.ttf")) if Path(root).exists() else []:
            n = f.name.lower()
            if any(s in n for s in ("emoji", "symbol", "webdings", "wingding", "braille", "math")):
                continue
            if not has_latin(str(f)):
                continue
            kind = "mono" if "mono" in n or "courier" in n else "hand" if any(s in n for s in ("hand", "script", "brush", "chalk", "marker")) else "text"
            out[kind].append(str(f))
    for k in out:
        out[k] = out[k][:40]
    return out


def is_val(path):
    return int(hashlib.md5(Path(path).name.encode()).hexdigest()[:8], 16) % 10 == 0


# ---------------------------------------------------------------- procedural content

@lru_cache(maxsize=256)
def font(path, size):
    try:
        return ImageFont.truetype(path, size) if path else ImageFont.load_default(size)
    except Exception:
        return ImageFont.load_default(size)


def pick_font(rng, kind):
    lst = SRC["fonts"][kind] or SRC["fonts"]["text"]
    return lst[rng.integers(len(lst))] if lst else None


def lowfreq(rng, h, w, cells=8):
    return cv2.resize(rng.random((cells, cells)).astype(np.float32), (w, h), interpolation=cv2.INTER_CUBIC)


def words(rng, n):
    return " ".join("".join(chr(97 + c) for c in rng.integers(0, 26, rng.integers(1, 10))) for _ in range(n))


def render_page(rng):
    kind = rng.choice(["page", "receipt", "card", "form", "blank"], p=[.5, .15, .1, .15, .1])
    if kind == "receipt":
        pw = int(rng.integers(260, 400)); ph = int(pw * rng.uniform(1.8, 3.5))
    elif kind == "card":
        pw = int(rng.integers(450, 700)); ph = int(pw * rng.choice([0.6, 0.75, 1.0]))
    else:
        pw = int(rng.integers(560, 860)); ph = int(pw * rng.choice([1.294, 1.414, 1.414]))
    r = rng.random()
    paper = (rng.integers(236, 256, 3) if r < .75 else np.array([252, 246, 222]) - rng.integers(0, 15, 3) if r < .88
             else rng.integers(170, 250, 3))  # white / cream / coloured
    img = Image.new("RGB", (pw, ph), tuple(int(c) for c in paper))
    dr = ImageDraw.Draw(img)
    ink = tuple(int(c) for c in rng.integers(0, 60, 3))
    m = int(pw * rng.uniform(0.05, 0.12))
    y = m
    if kind == "receipt":
        f = font(pick_font(rng, "mono"), int(pw / rng.uniform(18, 28)))
        while y < ph - m:
            line = words(rng, int(rng.integers(1, 3)))[:14]
            dr.text((m, y), line, fill=ink, font=f)
            dr.text((pw - m - f.size * 3, y), f"{rng.integers(1, 99)}.{rng.integers(0, 99):02d}", fill=ink, font=f)
            y += int(f.size * rng.uniform(1.2, 1.8))
    elif kind == "form":
        f = font(pick_font(rng, "text"), int(pw / rng.uniform(40, 60)))
        dr.text((m, y), words(rng, 3).upper(), fill=ink, font=font(pick_font(rng, "text"), f.size * 2)); y += f.size * 4
        rows, cols = int(rng.integers(6, 18)), int(rng.integers(2, 6))
        rh = min(int(f.size * 2.2), (ph - y - m) // rows)
        for i in range(rows + 1):
            dr.line([(m, y + i * rh), (pw - m, y + i * rh)], fill=ink, width=1)
        for j in range(cols + 1):
            x = m + j * (pw - 2 * m) // cols
            dr.line([(x, y), (x, y + rows * rh)], fill=ink, width=1)
        hand = font(pick_font(rng, "hand"), int(f.size * 1.4))
        for i in range(rows):
            for j in range(cols):
                if rng.random() < .6:
                    fnt, col = (hand, (20, 30, 120)) if rng.random() < .4 else (f, ink)
                    dr.text((m + j * (pw - 2 * m) // cols + 4, y + i * rh + 3), words(rng, 1)[:8], fill=col, font=fnt)
    elif kind != "blank":
        body = font(pick_font(rng, "text"), int(pw / rng.uniform(35, 60)))
        handwritten = rng.random() < .25
        if handwritten:
            body = font(pick_font(rng, "hand"), int(pw / rng.uniform(22, 35)))
            ink = (int(rng.integers(10, 40)), int(rng.integers(20, 50)), int(rng.integers(90, 160)))
        if not handwritten:
            dr.text((m, y), words(rng, 4).title(), fill=ink, font=font(pick_font(rng, "text"), int(body.size * 1.8))); y += body.size * 3
        while y < ph - m - body.size:
            if not handwritten and rng.random() < .08:  # picture / chart block
                bh = int(rng.uniform(.1, .25) * ph)
                c = tuple(int(v) for v in rng.integers(40, 220, 3))
                dr.rectangle([m, y, pw - m, min(ph - m, y + bh)], fill=c)
                y += bh + body.size
                continue
            n = int(rng.integers(4, 14))
            line = words(rng, n)
            while dr.textlength(line, font=body) > pw - 2 * m and " " in line:
                line = line.rsplit(" ", 1)[0]
            dy = int(rng.normal(0, body.size * .08)) if handwritten else 0
            dr.text((m + (int(rng.integers(0, body.size)) if handwritten else 0), y + dy), line, fill=ink, font=body)
            y += int(body.size * (rng.uniform(1.4, 2.0) if handwritten else rng.uniform(1.2, 1.5)))
            if rng.random() < .07:
                y += body.size
    a = np.asarray(img).astype(np.float32)
    a *= 1 + (lowfreq(rng, ph, pw, 6)[..., None] - .5) * rng.uniform(0, .06)  # paper unevenness
    return np.clip(a, 0, 255).astype(np.uint8)


def load_real_page(rng, path):
    a = cv2.imread(str(path), cv2.IMREAD_COLOR)
    if a is None:
        return render_page(rng)
    a = cv2.cvtColor(a, cv2.COLOR_BGR2RGB)
    h, w = a.shape[:2]
    if "dln_" in Path(path).name and rng.random() < .6:  # DocLayNet pages are square renders: vary the aspect
        h = int(w * rng.choice([1.294, 1.414]))
    s = min(1.0, 900 / max(h, w))
    return cv2.resize(a, (int(w * s), int(h * s)), interpolation=cv2.INTER_AREA)


def background(rng, W, H, split):
    bgs = SRC["bgs"][split]
    if bgs and rng.random() < .6:
        a = cv2.imread(str(bgs[rng.integers(len(bgs))]))
        if a is not None:
            a = cv2.cvtColor(a, cv2.COLOR_BGR2RGB)
            h, w = a.shape[:2]
            s = rng.uniform(.5, 1.0)
            ch, cw = int(h * s), int(w * s)
            y0, x0 = rng.integers(0, h - ch + 1), rng.integers(0, w - cw + 1)
            return cv2.resize(a[y0:y0 + ch, x0:x0 + cw], (W, H)).astype(np.float32)
    kind = rng.choice(["light", "wood", "noise", "dark", "grid"], p=[.42, .2, .15, .13, .10])
    n = lowfreq(rng, H, W, int(rng.integers(3, 12)))[..., None]
    if kind == "light":  # white/grey desks: the low-contrast case that breaks other scanners
        base = rng.uniform(175, 250) + rng.normal(0, 4, 3)
        a = base + (n - .5) * rng.uniform(4, 25)
    elif kind == "wood":
        xx = np.arange(W)[None, :] * math.cos(rng.uniform(0, math.pi)) + np.arange(H)[:, None] * math.sin(rng.uniform(0, math.pi))
        g = (np.sin(xx / rng.uniform(4, 15) + n[..., 0] * rng.uniform(5, 20)) + 1) / 2
        c1, c2 = rng.uniform([90, 50, 20], [200, 140, 90]), rng.uniform([40, 20, 5], [120, 80, 50])
        a = c2 + g[..., None] * (c1 - c2)
    elif kind == "noise":
        a = rng.uniform(30, 230, 3) + (cv2.GaussianBlur(rng.random((H, W, 3)).astype(np.float32), (0, 0), 1.5) - .5) * 60
    elif kind == "dark":
        a = rng.uniform(15, 80) + rng.normal(0, 5, 3) + (n - .5) * 20
    else:
        a = np.full((H, W, 3), rng.uniform(120, 240, 3), np.float32)
        step, col = int(rng.integers(20, 80)), rng.uniform(60, 200, 3)
        a[::step, :] = col; a[:, ::step] = col
    return np.broadcast_to(a, (H, W, 3)).astype(np.float32).copy()


def clutter(rng, img, W, H):
    """Desk objects: mugs/coins (ellipses), phones/books (rotated boxes), pens/cables (thick lines)."""
    for _ in range(int(rng.integers(1, 7))):
        c = tuple(float(v) for v in rng.uniform(0, 230, 3))
        x, y, r = int(rng.integers(W)), int(rng.integers(H)), int(rng.uniform(.03, .2) * max(W, H))
        k = rng.integers(3)
        if k == 0:
            cv2.ellipse(img, (x, y), (r, int(r * rng.uniform(.5, 1))), float(rng.uniform(0, 180)), 0, 360, c, -1, cv2.LINE_AA)
        elif k == 1:
            box = cv2.boxPoints(((x, y), (r * 2, r * rng.uniform(.4, 1.5)), float(rng.uniform(0, 180))))
            cv2.fillPoly(img, [box.astype(np.int32)], c, cv2.LINE_AA)
        else:
            th = rng.uniform(0, math.pi)
            d = np.array([math.cos(th), math.sin(th)]) * r * 2
            cv2.line(img, (int(x - d[0]), int(y - d[1])), (int(x + d[0]), int(y + d[1])), c, max(2, r // 8), cv2.LINE_AA)


def draw_hand(rng, img, quad, W, H):
    """Skin-coloured fingers + palm reaching over one page edge. Returns the occluder mask."""
    e = int(rng.integers(4))
    a, b = quad[e], quad[(e + 1) % 4]
    t = rng.uniform(0.0, 1.0) if rng.random() < .3 else rng.uniform(.15, .85)
    p = a + t * (b - a)
    tang = (b - a) / (np.linalg.norm(b - a) + 1e-9)
    nrm = np.array([tang[1], -tang[0]])
    if np.dot(nrm, p - quad.mean(0)) < 0:
        nrm = -nrm
    skin = np.array(rng.choice([[224, 172, 138], [198, 134, 66], [141, 85, 36], [241, 194, 160], [110, 64, 40]]), np.float32)
    fw = max(4, int(rng.uniform(.025, .05) * max(W, H)))
    mask = np.zeros((H, W), np.uint8)
    nf = int(rng.integers(1, 5))
    for i in range(nf):
        off = tang * (i - (nf - 1) / 2) * fw * 1.15
        tip = p + off - nrm * rng.uniform(.3, 2.5) * fw
        base = p + off + nrm * 6 * fw
        cv2.line(mask, tuple(int(v) for v in tip), tuple(int(v) for v in base), 255, fw, cv2.LINE_AA)
    c = p + nrm * 8 * fw
    cv2.ellipse(mask, (int(c[0]), int(c[1])), (int(nf * fw * 1.2 + fw), int(4 * fw)),
                math.degrees(math.atan2(tang[1], tang[0])), 0, 360, 255, -1, cv2.LINE_AA)
    m = cv2.GaussianBlur(mask.astype(np.float32) / 255, (0, 0), 1.0)[..., None]
    shadow = np.roll(m, (int(fw * .4), int(fw * .4)), (0, 1))
    img *= 1 - .35 * shadow
    shade = (.85 + .3 * lowfreq(rng, H, W, 4))[..., None]
    img[:] = img * (1 - m) + skin * shade * m
    return m[..., 0]


def photo_effects(rng, a, W, H):
    yy, xx = np.mgrid[0:H, 0:W].astype(np.float32)
    th = rng.uniform(0, 2 * math.pi)
    g = ((xx / W - .5) * math.cos(th) + (yy / H - .5) * math.sin(th))
    a *= (1 + g * rng.uniform(-.5, .5))[..., None]  # lighting gradient
    for _ in range(int(rng.choice([0, 0, 1, 2]))):  # glare
        cx, cy, s = rng.uniform(0, W), rng.uniform(0, H), rng.uniform(.03, .12) * max(W, H)
        blob = np.exp(-((xx - cx) ** 2 + (yy - cy) ** 2) / (2 * s * s)) * rng.uniform(.3, .9)
        a += (255 - a) * blob[..., None]
    a *= rng.uniform(.9, 1.1, 3)  # colour cast
    r2 = ((xx / W - .5) ** 2 + (yy / H - .5) ** 2) / .5
    a *= (1 - rng.uniform(0, .45) * r2)[..., None]  # vignetting
    a = 255 * (np.clip(a, 0, 255) / 255) ** rng.uniform(.75, 1.35)  # exposure
    dark = rng.random() < .2
    if dark:  # low light: dim, flat, noisy
        a = a * rng.uniform(.15, .5) + rng.uniform(0, 10)
    if rng.random() < .25:
        a = cv2.GaussianBlur(a, (0, 0), rng.uniform(.5, 2.5))
    elif rng.random() < .4:  # motion blur (hand shake)
        k = int(rng.integers(3, 25)); ker = np.zeros((k, k), np.float32); ker[k // 2] = 1
        ker = cv2.warpAffine(ker, cv2.getRotationMatrix2D((k / 2 - .5, k / 2 - .5), rng.uniform(0, 180), 1), (k, k))
        a = cv2.filter2D(a, -1, ker / max(ker.sum(), 1e-6))
    if rng.random() < .2:
        s = rng.uniform(.4, .8)
        a = cv2.resize(cv2.resize(a, (int(W * s), int(H * s)), interpolation=cv2.INTER_AREA), (W, H))
    a += rng.normal(0, rng.uniform(4, 16) if dark else rng.uniform(0, 7), a.shape).astype(np.float32)
    return np.clip(a, 0, 255).astype(np.uint8)


# ---------------------------------------------------------------- one sample

def make_sample(rng, W, H, split, negative):
    img = background(rng, W, H, split)
    if negative:
        if rng.random() < .5:  # non-document clutter
            clutter(rng, img, W, H)
        if rng.random() < .3:
            q = place_quad(rng, camera_quad(rng, 1.3), W, H, 0)
            draw_hand(rng, img, q, W, H)
        return photo_effects(rng, img, W, H), None

    if rng.random() < .5:
        clutter(rng, img, W, H)
    docs = SRC["docs"][split]
    page = load_real_page(rng, docs[rng.integers(len(docs))]) if docs and rng.random() < .55 else render_page(rng)
    page = np.rot90(page, int(rng.choice([0, 0, 0, 1, 2, 3]))).copy()
    ph, pw = page.shape[:2]
    if rng.random() < .3:  # fold: one side of a fold line slightly darker
        f = page.astype(np.float32)
        if rng.random() < .5:
            f[:, int(rng.uniform(.3, .7) * pw):] *= rng.uniform(.88, .97)
        else:
            f[int(rng.uniform(.3, .7) * ph):] *= rng.uniform(.88, .97)
        page = f.astype(np.uint8)

    cut = int(rng.choice([1, 2], p=[.6, .4])) if rng.random() < .16 else 0
    quad = place_quad(rng, camera_quad(rng, ph / pw), W, H, cut)
    edge = max(np.linalg.norm(quad - np.roll(quad, 1, 0), axis=1))
    s = edge * 1.3 / max(pw, ph)
    if s < 1:  # pre-shrink so remap doesn't alias text
        page = cv2.resize(page, (max(2, int(pw * s)), max(2, int(ph * s))), interpolation=cv2.INTER_AREA)
        ph, pw = page.shape[:2]
    src = np.float32([[0, 0], [pw, 0], [pw, ph], [0, ph]])
    Hinv = np.linalg.inv(cv2.getPerspectiveTransform(src, quad.astype(np.float32)))
    yy, xx = np.mgrid[0:H, 0:W].astype(np.float32)
    den = Hinv[2, 0] * xx + Hinv[2, 1] * yy + Hinv[2, 2]
    u = (Hinv[0, 0] * xx + Hinv[0, 1] * yy + Hinv[0, 2]) / den
    v = (Hinv[1, 0] * xx + Hinv[1, 1] * yy + Hinv[1, 2]) / den
    if rng.random() < .4:  # mild curl: edges bow, corners stay fixed
        v = v - rng.uniform(-.025, .025) * ph * np.sin(np.pi * np.clip(u / pw, 0, 1))
        u = u - rng.uniform(-.015, .015) * pw * np.sin(np.pi * np.clip(v / ph, 0, 1))
    u, v = u.astype(np.float32), v.astype(np.float32)
    shade = page.astype(np.float32) * (1 + rng.uniform(-.08, .08) * np.sin(np.linspace(0, rng.uniform(1, 3) * np.pi, pw)))[None, :, None]
    warped = cv2.remap(shade, u, v, cv2.INTER_LINEAR, borderMode=cv2.BORDER_CONSTANT)
    mask = cv2.remap(np.ones((ph, pw), np.float32), u, v, cv2.INTER_LINEAR, borderMode=cv2.BORDER_CONSTANT)
    if rng.random() < .7:  # drop shadow
        sh = cv2.GaussianBlur(np.roll(mask, (int(rng.integers(-8, 9)), int(rng.integers(-8, 9))), (0, 1)), (0, 0), rng.uniform(2, 10))
        img *= (1 - rng.uniform(.15, .5) * sh)[..., None]
    img = img * (1 - mask[..., None]) + warped * mask[..., None]

    corners = order_corners(quad)
    inside = (corners[:, 0] >= 0) & (corners[:, 0] < W) & (corners[:, 1] >= 0) & (corners[:, 1] < H)
    vis = np.where(inside, 2, 0)
    if rng.random() < .3:
        hm = draw_hand(rng, img, quad, W, H)
        for i in np.where(inside)[0]:
            if hm[int(corners[i, 1]), int(corners[i, 0])] > .5:
                vis[i] = 1
    ys, xs = np.nonzero(mask > .5)
    if len(xs) < 50:
        return photo_effects(rng, img, W, H), None
    x0, x1, y0, y1 = xs.min(), xs.max() + 1, ys.min(), ys.max() + 1
    kp = np.clip(corners / [W, H], 0, 1)
    label = (f"0 {(x0 + x1) / 2 / W:.6f} {(y0 + y1) / 2 / H:.6f} {(x1 - x0) / W:.6f} {(y1 - y0) / H:.6f} "
             + " ".join(f"{x:.6f} {y:.6f} {int(k)}" for (x, y), k in zip(kp, vis)))
    return photo_effects(rng, img, W, H), label


def _init(src):
    SRC.update(src)
    try:
        os.nice(15)  # keep the server responsive
    except OSError:
        pass
    cv2.setNumThreads(1)


def _job(a):
    out, split, i, seed, size, neg_frac = a
    rng = np.random.default_rng([seed, SPLIT_ID[split], i])
    W, H = {0: (size * 3 // 4, size), 1: (size, size * 3 // 4), 2: (size * 9 // 16, size), 3: (size, size * 9 // 16)}[
        int(rng.choice(4, p=[.6, .25, .1, .05]))]
    img, label = make_sample(rng, W, H, split, rng.random() < neg_frac)
    name = f"{split}_{i:06d}"
    ok, buf = cv2.imencode(".jpg", cv2.cvtColor(img, cv2.COLOR_RGB2BGR), [cv2.IMWRITE_JPEG_QUALITY, int(rng.integers(45, 96))])
    (out / "images" / split / f"{name}.jpg").write_bytes(buf.tobytes())
    (out / "labels" / split / f"{name}.txt").write_text((label + "\n") if label else "")
    return label is not None


# ---------------------------------------------------------------- real-photo validation

def write_real(out, name, rgb, corners, split="val_real", rng=None):
    """corners: (4,2) pixel coords in any order, or None for 'no document'.
    rng given (training frames): photometric effects + random JPEG quality, never geometric changes."""
    h, w = rgb.shape[:2]
    s = 640 / max(h, w)
    rgb = cv2.resize(rgb, (int(w * s), int(h * s)), interpolation=cv2.INTER_AREA)
    H, W = rgb.shape[:2]
    q = 92
    if rng is not None:
        if rng.random() < .7:
            rgb = photo_effects(rng, rgb.astype(np.float32), W, H)
        q = int(rng.integers(45, 96))
    cv2.imwrite(str(out / "images" / split / f"{name}.jpg"), cv2.cvtColor(rgb, cv2.COLOR_RGB2BGR), [cv2.IMWRITE_JPEG_QUALITY, q])
    label = ""
    if corners is not None:
        c = order_corners(np.asarray(corners, float) * s)
        inside = (c[:, 0] >= 0) & (c[:, 0] < W) & (c[:, 1] >= 0) & (c[:, 1] < H)
        poly = clip_poly(c, W, H)
        x0, y0 = poly.min(0); x1, y1 = poly.max(0)
        kp = np.clip(c / [W, H], 0, 1)
        label = (f"0 {(x0 + x1) / 2 / W:.6f} {(y0 + y1) / 2 / H:.6f} {(x1 - x0) / W:.6f} {(y1 - y0) / H:.6f} "
                 + " ".join(f"{x:.6f} {y:.6f} {2 if k else 0}" for (x, y), k in zip(kp, inside)) + "\n")
    (out / "labels" / split / f"{name}.txt").write_text(label)


def build_smartdoc(cache, out, n_val, n_train, val_bgs, seed):
    """Split by background: frames of val_bgs -> val_real, frames of the other backgrounds -> train.
    About 6,000 frames per background; keep every step-th frame of each video."""
    tgz = _fetch(SMARTDOC[0], cache / "dl" / "smartdoc_frames.tar.gz", sha256=SMARTDOC[1])
    step_val = max(1, 6000 * len(val_bgs) // max(n_val, 1))
    step_tr = max(1, 6000 * (5 - len(val_bgs)) // max(n_train, 1)) if n_train else 0
    ext = cache / "smartdoc_frames"  # kept frames go to disk, not RAM
    keep, meta = set(), None
    with tarfile.open(tgz, "r|gz") as tf:  # one streaming pass
        for m in tf:
            if m.name.endswith("metadata.csv.gz"):
                meta = gzip.decompress(tf.extractfile(m).read()).decode()
            elif m.name.endswith(".jpeg"):
                key = Path(*Path(m.name).parts[-3:])  # backgroundXX/model/frame_NNNN.jpeg
                step = step_val if key.parts[0] in val_bgs else step_tr
                if ".." in key.parts or not step or (int(key.stem.split("_")[-1]) - 1) % step:
                    continue
                keep.add(key.as_posix())
                if not (ext / key).exists():
                    (ext / key).parent.mkdir(parents=True, exist_ok=True)
                    (ext / key).write_bytes(tf.extractfile(m).read())
    bgs = {k.split("/")[0] for k in keep}
    assert set(val_bgs) <= bgs, f"--real-val-bgs {sorted(val_bgs)} not all in the archive's backgrounds {sorted(bgs)}"
    rng = np.random.default_rng([seed, 7])
    counts = {"train": 0, "val_real": 0}
    for row in csv.DictReader(io.StringIO(meta)):
        if row["image_path"] not in keep:
            continue
        split = "val_real" if row["image_path"].split("/")[0] in val_bgs else "train"
        rgb = cv2.cvtColor(cv2.imread(str(ext / row["image_path"])), cv2.COLOR_BGR2RGB)
        c = [[float(row[f"{p}_x"]), float(row[f"{p}_y"])] for p in ("tl", "tr", "br", "bl")]
        k = counts[split]
        if split == "train":
            write_real(out, f"train_smartdoc_{k:05d}", rgb, c, "train", rng)
        else:
            write_real(out, f"smartdoc_{k:05d}", rgb, c)
        counts[split] += 1
    return {**counts, "val_backgrounds": sorted(val_bgs), "train_backgrounds": sorted(bgs - set(val_bgs))}


def build_own(out, d):
    """d/corners.csv: filename,x1,y1,x2,y2,x3,y3,x4,y4 (pixels, any order; leave coords empty for 'no document')."""
    k = 0
    for row in csv.reader(open(Path(d) / "corners.csv")):
        if not row or row[0].startswith("#") or row[0] == "filename":
            continue
        a = cv2.imread(str(Path(d) / row[0]))
        if a is None:
            print(f"  own photo not found: {row[0]}")
            continue
        vals = [float(x) for x in row[1:9] if x.strip()]
        write_real(out, f"own_{Path(row[0]).stem}", cv2.cvtColor(a, cv2.COLOR_BGR2RGB), np.reshape(vals, (4, 2)) if len(vals) == 8 else None)
        k += 1
    return k


# ---------------------------------------------------------------- checks and previews

def check_labels(out, split):
    n_img = n_pos = 0
    for f in sorted((out / "labels" / split).glob("*.txt")):
        n_img += 1
        for line in f.read_text().splitlines():
            v = [float(x) for x in line.split()]
            assert len(v) == 17 and v[0] == 0, f"{f}: expected 17 values, class 0"
            assert all(0 <= x <= 1 for x in v[1:5] + v[5::3] + v[6::3]), f"{f}: value outside [0,1]"
            assert all(int(k) in (0, 1, 2) for k in v[7::3]), f"{f}: bad visibility"
            assert (out / "images" / split / (f.stem + ".jpg")).exists(), f"{f}: image missing"
            n_pos += 1
    return n_img, n_pos


def preview(out, split, n, dest):
    dest = Path(dest); dest.mkdir(parents=True, exist_ok=True)
    cols = [(0, 0, 255), (0, 200, 0), (255, 0, 0), (0, 220, 255)]  # TL red, TR green, BR blue, BL yellow (BGR)
    for f in sorted((out / "labels" / split).glob("*.txt"))[:n]:
        im = cv2.imread(str(out / "images" / split / (f.stem + ".jpg")))
        H, W = im.shape[:2]
        for line in f.read_text().splitlines():
            v = [float(x) for x in line.split()]
            cx, cy, bw, bh = v[1] * W, v[2] * H, v[3] * W, v[4] * H
            cv2.rectangle(im, (int(cx - bw / 2), int(cy - bh / 2)), (int(cx + bw / 2), int(cy + bh / 2)), (255, 0, 255), 1)
            pts = [(int(v[5 + 3 * i] * W), int(v[6 + 3 * i] * H), int(v[7 + 3 * i])) for i in range(4)]
            cv2.polylines(im, [np.array([p[:2] for p in pts])], True, (255, 255, 0), 1, cv2.LINE_AA)
            for i, (x, y, k) in enumerate(pts):
                cv2.circle(im, (x, y), 7, cols[i], 2 if k == 2 else -1 if k == 1 else 1)
                cv2.putText(im, ["TL", "TR", "BR", "BL"][i] + f"/{k}", (x + 6, y - 6), cv2.FONT_HERSHEY_SIMPLEX, .5, cols[i], 2)
        cv2.imwrite(str(dest / (f.stem + ".jpg")), im)


# ---------------------------------------------------------------- main

def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--out", default="data")
    ap.add_argument("--cache", default="cache", help="downloads and extracted sources")
    ap.add_argument("--train", type=int, default=30000)
    ap.add_argument("--val", type=int, default=2000)
    ap.add_argument("--size", type=int, default=640, help="long edge in pixels")
    ap.add_argument("--seed", type=int, default=0)
    ap.add_argument("--workers", type=int, default=min(8, os.cpu_count() or 1))
    ap.add_argument("--negatives", type=float, default=0.10)
    ap.add_argument("--doclaynet", type=int, default=3000, help="DocLayNet pages to fetch (0 = skip)")
    ap.add_argument("--smartdoc", type=int, default=400, help="SmartDoc frames for val_real (0 = skip SmartDoc)")
    ap.add_argument("--smartdoc-train", type=int, default=4000, help="SmartDoc frames for train, from the other backgrounds (0 = none)")
    ap.add_argument("--real-val-bgs", default="background04,background05", help="SmartDoc backgrounds held out for val_real")
    ap.add_argument("--own-photos", help="folder with corners.csv + photos, added to val_real")
    ap.add_argument("--no-download", action="store_true", help="procedural documents/backgrounds only")
    ap.add_argument("--preview", nargs=2, metavar=("N", "DIR"), help="draw labels on the first N train images")
    a = ap.parse_args()
    out, cache = Path(a.out).resolve(), Path(a.cache).resolve()
    a.workers = max(1, min(a.workers, 8))

    used, docs, bgs = [], [], []
    fonts = system_fonts()
    steps = [] if a.no_download else [
        ("funsd", lambda: docs.extend(get_funsd(cache))),
        ("doclaynet", lambda: docs.extend(get_doclaynet(cache, a.doclaynet)) if a.doclaynet else None),
        ("coco", lambda: bgs.extend(get_coco(cache))),
        ("fonts", lambda: [fonts[k].extend(v) for k, v in get_fonts(cache).items()]),
    ]
    for name, fn in steps:
        try:
            print(f"source: {name}", flush=True)
            fn()
            used.append(name)
        except Exception as e:
            print(f"  WARNING: {name} unavailable ({e}); continuing without it", flush=True)
    src = {"docs": {"train": [p for p in docs if not is_val(p)], "val": [p for p in docs if is_val(p)]},
           "bgs": {"train": [p for p in bgs if not is_val(p)], "val": [p for p in bgs if is_val(p)]},
           "fonts": fonts}
    print(f"real pages: {len(docs)}, background photos: {len(bgs)}, fonts: { {k: len(v) for k, v in fonts.items()} }")

    for split, n in (("train", a.train), ("val", a.val)):
        stamp = out / f".done_{split}"
        sig = json.dumps({"n": n, "seed": a.seed, "size": a.size, "sources": used, "version": 2})
        if stamp.exists() and stamp.read_text() == sig:
            print(f"{split}: already built ({n})")
            continue
        for d in ("images", "labels"):
            (out / d / split).mkdir(parents=True, exist_ok=True)
        jobs = [(out, split, i, a.seed, a.size, a.negatives) for i in range(n)]
        with Pool(a.workers, initializer=_init, initargs=(src,)) as pool:
            for k, _ in enumerate(pool.imap_unordered(_job, jobs, chunksize=16), 1):
                if k % 1000 == 0 or k == n:
                    print(f"{split}: {k}/{n}", flush=True)
        stamp.write_text(sig)

    if not a.no_download and a.smartdoc or a.own_photos:
        for d in ("images", "labels"):
            (out / d / "val_real").mkdir(parents=True, exist_ok=True)
    stamp, smartdoc = out / ".done_smartdoc", None
    sig = {"val": a.smartdoc, "train": a.smartdoc_train, "val_bgs": a.real_val_bgs, "seed": a.seed}
    if not a.no_download and a.smartdoc:
        old = json.loads(stamp.read_text()) if stamp.exists() and stamp.read_text().startswith("{") else {}
        if old.get("sig") == sig:
            smartdoc = old["split"]
        else:
            def drop():  # frames of an older or half-finished split
                for f in [*out.glob("*/train/train_smartdoc_*"), *out.glob("*/val_real/smartdoc_*")]:
                    f.unlink()
            try:
                print("source: smartdoc (split by background)", flush=True)
                drop()
                smartdoc = build_smartdoc(cache, out, a.smartdoc, a.smartdoc_train, set(a.real_val_bgs.split(",")), a.seed)
                stamp.write_text(json.dumps({"sig": sig, "split": smartdoc}))
            except Exception as e:
                drop()
                if isinstance(e, AssertionError):
                    raise  # wrong background names: fail loudly rather than train without real photos
                print(f"  WARNING: SmartDoc unavailable ({e}); val_real will only hold your own photos", flush=True)
        if smartdoc:
            used.append("smartdoc")
            print(f"smartdoc: {smartdoc}")
    if a.own_photos:
        build_own(out, a.own_photos)

    base = {"path": str(out), "names": {0: "document"}, "kpt_shape": [4, 3], "flip_idx": [1, 0, 3, 2],
            "kpt_names": {0: ["top_left", "top_right", "bottom_right", "bottom_left"]}, "kpt_oks_sigmas": [0.025] * 4}
    import yaml
    yaml.safe_dump({**base, "train": "images/train", "val": "images/val"}, open(out / "data.yaml", "w"), sort_keys=False)
    if (out / "images" / "val_real").exists() and any((out / "images" / "val_real").iterdir()):
        yaml.safe_dump({**base, "train": "images/train", "val": "images/val_real"}, open(out / "data_real.yaml", "w"), sort_keys=False)
    (out / "sources.json").write_text(json.dumps({"used": used, "smartdoc_split": smartdoc,
                                                  "licences": {k: LICENCES[k] for k in used if k in LICENCES}}, indent=2))

    for split in ("train", "val", "val_real"):
        if (out / "labels" / split).exists():
            n_img, n_pos = check_labels(out, split)
            print(f"check {split}: {n_img} images, {n_pos} documents, labels OK")
    if a.preview:
        preview(out, "train", int(a.preview[0]), a.preview[1])
        print(f"previews in {a.preview[1]}")


if __name__ == "__main__":
    sys.exit(main())
