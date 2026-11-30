#!/usr/bin/env python3
"""Compare two renders of the same skeleton and pose (reference vs stand-in), tolerant of anti-aliasing noise.

  pixcmp.py REF.png OWN.png [--side-by-side OUT.png] [--noise-ref REF2.png]

Prints one JSON object with:
  mad        mean absolute difference over the union of both foregrounds (0..255), after a 1.2 px blur
  bad_frac   share of foreground pixels whose blurred difference exceeds 40 (a real change of colour or shape)
  iou        intersection over union of the two foreground masks
  stray_px   foreground pixels of OWN that lie further than `margin` px from any REF foreground pixel (a piece drawn
             where the reference has nothing: the Phrog Parasite worm), and the same the other way (missing)
  verdict    "same" | "differs" | "stray" | "missing"
Foreground = pixels that differ from the clear colour (128,128,128) by more than 6 in any channel.
Tolerance: --noise-ref (a second render of the reference, same engine) gives the floor; the verdict thresholds are
max(default, 3 x that floor).
"""
import sys, json, argparse
import numpy as np
from PIL import Image, ImageFilter

BG = np.array([128, 128, 128], dtype=np.int16)


def load(p):
    im = Image.open(p).convert("RGB")
    return im


def fg(arr):
    return (np.abs(arr.astype(np.int16) - BG).max(axis=2) > 6)


def dilate(mask, r):
    # box dilation without scipy
    m = mask.copy()
    for _ in range(r):
        n = m.copy()
        n[1:, :] |= m[:-1, :]; n[:-1, :] |= m[1:, :]; n[:, 1:] |= m[:, :-1]; n[:, :-1] |= m[:, 1:]
        m = n
    return m


def metrics(ref_im, own_im, margin=6):
    a, b = np.asarray(ref_im), np.asarray(own_im)
    if a.shape != b.shape:
        return {"error": "size differs %s %s" % (a.shape, b.shape)}
    ba = np.asarray(ref_im.filter(ImageFilter.GaussianBlur(1.2))).astype(np.int16)
    bb = np.asarray(own_im.filter(ImageFilter.GaussianBlur(1.2))).astype(np.int16)
    fa, fb = fg(a), fg(b)
    union = fa | fb
    n = max(int(union.sum()), 1)
    d = np.abs(ba - bb).max(axis=2)
    mad = float(np.abs(ba - bb).mean(axis=2)[union].sum() / n) if union.any() else 0.0
    bad = float((d[union] > 40).sum() / n) if union.any() else 0.0
    iou = float((fa & fb).sum() / n) if union.any() else 1.0
    stray = int((fb & ~dilate(fa, margin)).sum())
    miss = int((fa & ~dilate(fb, margin)).sum())
    bbox = lambda m: [int(v) for v in (np.where(m.any(0))[0][[0, -1]].tolist() + np.where(m.any(1))[0][[0, -1]].tolist())] if m.any() else []
    return {"mad": round(mad, 3), "bad_frac": round(bad, 5), "iou": round(iou, 5), "stray_px": stray, "missing_px": miss,
            "fg_px_ref": int(fa.sum()), "fg_px_own": int(fb.sum()), "bbox_ref": bbox(fa), "bbox_own": bbox(fb)}


def verdict(m, floor=None):
    f = floor or {"mad": 0, "bad_frac": 0, "stray_px": 0, "missing_px": 0}
    if "error" in m:
        return "error"
    if m["stray_px"] > max(40, 3 * f["stray_px"]):
        return "stray"
    if m["missing_px"] > max(40, 3 * f["missing_px"]):
        return "missing"
    if m["mad"] > max(2.0, 3 * f["mad"]) or m["bad_frac"] > max(0.02, 3 * f["bad_frac"]):
        return "differs"
    return "same"


def side_by_side(ref_im, own_im, out):
    a, b = np.asarray(ref_im).astype(np.int16), np.asarray(own_im).astype(np.int16)
    diff = np.clip(np.abs(a - b) * 3, 0, 255).astype(np.uint8)
    w, h = ref_im.size
    canvas = Image.new("RGB", (w * 3, h), (0, 0, 0))
    canvas.paste(ref_im, (0, 0)); canvas.paste(own_im, (w, 0)); canvas.paste(Image.fromarray(diff), (2 * w, 0))
    canvas.save(out)


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("ref"); ap.add_argument("own")
    ap.add_argument("--side-by-side"); ap.add_argument("--noise-ref")
    a = ap.parse_args()
    r, o = load(a.ref), load(a.own)
    m = metrics(r, o)
    floor = metrics(r, load(a.noise_ref)) if a.noise_ref else None
    m["verdict"] = verdict(m, floor)
    if a.side_by_side:
        side_by_side(r, o, a.side_by_side)
    print(json.dumps(m))
