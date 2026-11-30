#!/usr/bin/env python3
"""Compare the creature in a frame captured on the phone with the desktop reference render of the same skeleton,
animation and time. Tolerant of scale, position, UI overlays and compression. First version; see README.md.

  phone_compare.py FRAME.png --ref-black REF_ON_BLACK.png --ref-white REF_ON_WHITE.png [--out report.json] [--debug dbg.png]
                   [--scale-min 0.15 --scale-max 1.2] [--ref-also OTHER_TIME.png ...]

The reference is rendered twice (black and white clear colour; sweep.py render with RC_CLEAR) so its silhouette and colour
can be recovered without engine changes: alpha = 1 - (white - black) / 255, colour = black / alpha.

What it does
  1. finds the creature: masked normalised cross-correlation of gradient magnitude (colour- and compression-tolerant)
     over a range of scales; reports score, scale and position.
  2. inside the matched silhouette (eroded 3 px) compares the colour, after a per-channel gain/offset fit (tone mapping,
     JPEG, overlays of low alpha) and a 1.5 px blur: share of the silhouette that is wrong (interior_bad_frac).
  3. in a ring around the silhouette (from 6 px to --ring, default 50 percent of its size) counts edge energy the reference does not
     have (ring_extra), compared with the same count on the frame's own background far from the creature: a stray piece is
     a ring_extra well above that baseline. Only a suspicion: background art and UI near the creature produce it too.
Verdict: "match", "interior differs", "stray suspect", "not found" (score < 0.35).
"""
import argparse, json, sys
import numpy as np
import cv2


def matte(black, white):
    b, w = black.astype(np.float32), white.astype(np.float32)
    alpha = np.clip(1.0 - (w - b).mean(axis=2) / 255.0, 0, 1)
    color = np.where(alpha[..., None] > 0.02, b / np.maximum(alpha[..., None], 0.02), 0)
    return np.clip(color, 0, 255), alpha


def grad(img_gray):
    g = cv2.GaussianBlur(img_gray, (0, 0), 1.2)
    gx = cv2.Sobel(g, cv2.CV_32F, 1, 0)
    gy = cv2.Sobel(g, cv2.CV_32F, 0, 1)
    return cv2.magnitude(gx, gy)


def find(frame, color, alpha, smin, smax, steps=28):
    gray_f = cv2.cvtColor(frame, cv2.COLOR_BGR2GRAY).astype(np.float32)
    gf = grad(gray_f)
    best = (-1, None, None)
    ys, xs = np.where(alpha > 0.5)
    y0, y1, x0, x1 = ys.min(), ys.max() + 1, xs.min(), xs.max() + 1
    col, al = color[y0:y1, x0:x1], alpha[y0:y1, x0:x1]
    gray_t = cv2.cvtColor(col.astype(np.uint8), cv2.COLOR_BGR2GRAY).astype(np.float32)
    for s in np.geomspace(smin, smax, steps):
        w, h = int(col.shape[1] * s), int(col.shape[0] * s)
        if w < 80 or h < 80 or w >= frame.shape[1] or h >= frame.shape[0]:
            continue
        t = cv2.resize(gray_t, (w, h), interpolation=cv2.INTER_AREA)
        m = (cv2.resize(al, (w, h), interpolation=cv2.INTER_AREA) > 0.5).astype(np.float32)
        gt = grad(t) * m
        r = cv2.matchTemplate(gf, gt, cv2.TM_CCOEFF_NORMED, mask=m)
        r[~np.isfinite(r)] = -1
        _, mx, _, loc = cv2.minMaxLoc(r)
        if mx > best[0]:
            best = (mx, s, loc)
    # Refine the scale around the coarse best.
    if best[1] is not None:
        for s in np.linspace(best[1] * 0.93, best[1] * 1.07, 15):
            w, h = int(col.shape[1] * s), int(col.shape[0] * s)
            if w < 80 or h < 80 or w >= frame.shape[1] or h >= frame.shape[0]:
                continue
            t = cv2.resize(gray_t, (w, h), interpolation=cv2.INTER_AREA)
            m = (cv2.resize(al, (w, h), interpolation=cv2.INTER_AREA) > 0.5).astype(np.float32)
            r = cv2.matchTemplate(gf, grad(t) * m, cv2.TM_CCOEFF_NORMED, mask=m)
            r[~np.isfinite(r)] = -1
            _, mx, _, loc = cv2.minMaxLoc(r)
            if mx > best[0]:
                best = (mx, s, loc)
    return best, (y0, y1, x0, x1)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("frame"); ap.add_argument("--ref-black", required=True); ap.add_argument("--ref-white", required=True)
    ap.add_argument("--out"); ap.add_argument("--debug"); ap.add_argument("--ring", type=float, default=0.5, help="ring width as a share of the creature size"); ap.add_argument("--scale-min", type=float, default=0.15); ap.add_argument("--scale-max", type=float, default=1.2)
    a = ap.parse_args()
    frame = cv2.imread(a.frame, cv2.IMREAD_COLOR)
    color, alpha = matte(cv2.imread(a.ref_black, cv2.IMREAD_COLOR), cv2.imread(a.ref_white, cv2.IMREAD_COLOR))
    (score, s, loc), (y0, y1, x0, x1) = find(frame, color, alpha, a.scale_min, a.scale_max)
    res = {"score": round(float(score), 4), "scale": None if s is None else round(float(s), 4), "pos": None if loc is None else [int(loc[0]), int(loc[1])]}
    if s is None or score < 0.35:
        res["verdict"] = "not found"
    else:
        col, al = color[y0:y1, x0:x1], alpha[y0:y1, x0:x1]
        w, h = int(col.shape[1] * s), int(col.shape[0] * s)
        tcol = cv2.resize(col, (w, h), interpolation=cv2.INTER_AREA)
        tal = cv2.resize(al, (w, h), interpolation=cv2.INTER_AREA)
        fx, fy = loc
        patch = frame[fy:fy + h, fx:fx + w].astype(np.float32)
        sil = (tal > 0.9)
        inner = cv2.erode(sil.astype(np.uint8), np.ones((7, 7), np.uint8)).astype(bool)
        # Per-channel gain / offset fit on the interior, then a blurred comparison.
        fit = np.zeros_like(tcol)
        for c in range(3):
            A = np.vstack([tcol[..., c][inner], np.ones(inner.sum())]).T
            k = np.linalg.lstsq(A, patch[..., c][inner], rcond=None)[0]
            fit[..., c] = tcol[..., c] * k[0] + k[1]
        d = np.abs(cv2.GaussianBlur(np.clip(fit, 0, 255), (0, 0), 1.5) - cv2.GaussianBlur(patch, (0, 0), 1.5)).max(axis=2)
        res["interior_bad_frac"] = round(float((d[inner] > 48).mean()), 4)
        res["interior_mad"] = round(float(d[inner].mean()), 3)
        # Ring: edge energy around the silhouette that the reference does not have, against the frame's own background.
        gfr = grad(cv2.cvtColor(frame, cv2.COLOR_BGR2GRAY).astype(np.float32))
        ring_w = max(6, int(a.ring * max(w, h)))
        big = cv2.copyMakeBorder(sil.astype(np.uint8), ring_w, ring_w, ring_w, ring_w, cv2.BORDER_CONSTANT)
        ring = cv2.dilate(big, np.ones((2 * ring_w + 1, 2 * ring_w + 1), np.uint8)) - cv2.dilate(big, np.ones((13, 13), np.uint8))
        ys, xs = np.where(ring > 0)
        ys, xs = ys + fy - ring_w, xs + fx - ring_w
        keep = (ys >= 0) & (ys < frame.shape[0]) & (xs >= 0) & (xs < frame.shape[1])
        e = gfr[ys[keep], xs[keep]]
        thresh = 60.0
        res["ring_extra"] = round(float((e > thresh).mean()), 4) if e.size else 0.0
        # Baseline: the same count on the whole frame minus the creature box.
        mask = np.ones(frame.shape[:2], bool)
        mask[max(fy - ring_w, 0):fy + h + ring_w, max(fx - ring_w, 0):fx + w + ring_w] = False
        res["frame_edge_baseline"] = round(float((gfr[mask] > thresh).mean()), 4) if mask.any() else 0.0
        if res["interior_bad_frac"] > 0.12:
            res["verdict"] = "interior differs"
        elif res["ring_extra"] > 3 * res["frame_edge_baseline"] + 0.02:
            res["verdict"] = "stray suspect"
        else:
            res["verdict"] = "match"
        if a.debug:
            dbg = frame.copy()
            cv2.rectangle(dbg, (fx, fy), (fx + w, fy + h), (0, 255, 0), 2)
            cv2.imwrite(a.debug, dbg)
    print(json.dumps(res))
    if a.out:
        json.dump(res, open(a.out, "w"), indent=1)
    sys.exit(0 if res["verdict"] == "match" else 2)


main()
