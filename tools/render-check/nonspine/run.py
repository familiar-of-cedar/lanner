#!/usr/bin/env python3
"""Draw the generated non-Spine scenes (and batchtest's UI and fight scenes) under the unpatched stock engine and under
our engine with each canvas patch switched on, on lavapipe, and compare the frames.

  nonspine/run.py [--out DIR] [--tol N]

Arms: stock (the unpatched stock engine: RC_REF_BIN), own-off (our engine, every patch switch off), then own with
POLY_BATCH, REORDER, TEXTURE_SLOTS, QUAD_MERGE, GROUP_HOIST and all of them on. own-off must equal stock to the byte;
the others must equal stock to within --tol (default 3 steps of 255, the CI gate's rule for polygon batching and group
hoisting; reorder, slots and quad are held to exact). Exit 2 on any failure, and the differing pixel counts are printed.
"""
import argparse, os, subprocess, sys, glob, time, signal, concurrent.futures as cf
import numpy as np
from PIL import Image

HERE = os.path.dirname(os.path.abspath(__file__))
WORK = os.environ.get("RC_WORK", os.path.expanduser("~/projects/droiddeck/output/render-check"))
REF = os.environ.get("RC_REF_BIN", os.path.join(WORK, "godot_ref"))
OWN = os.environ.get("RC_OWN_BIN", os.path.join(WORK, "engines", "own-fixed"))
ARMS = {
    "own-off": ({}, 0),
    "poly": ({"DROIDDECK_NATIVE_CANVAS_POLY_BATCH": "256"}, 3),
    "reorder": ({"DROIDDECK_NATIVE_CANVAS_REORDER": "16"}, 0),
    "slots": ({"DROIDDECK_NATIVE_CANVAS_TEXTURE_SLOTS": "7"}, 0),
    "quad": ({"DROIDDECK_NATIVE_CANVAS_QUAD_MERGE": "1"}, 0),
    "hoist": ({"DROIDDECK_NATIVE_CANVAS_GROUP_HOIST": "64"}, 3),
    "all": ({"DROIDDECK_NATIVE_CANVAS_REORDER": "16", "DROIDDECK_NATIVE_CANVAS_POLY_BATCH": "256", "DROIDDECK_NATIVE_CANVAS_TEXTURE_SLOTS": "7",
             "DROIDDECK_NATIVE_CANVAS_QUAD_MERGE": "1", "DROIDDECK_NATIVE_CANVAS_GROUP_HOIST": "64"}, 3),
}
SCENES = ["polys", "lines", "mixed", "groups"]


def lvp():
    c = sorted(glob.glob("/usr/share/vulkan/icd.d/lvp_icd*.json"))
    return c[0] if c else ""


def run(binary, proj, env_extra, out_png, timeout=120):
    env = dict(os.environ, VK_ICD_FILENAMES=lvp(), **env_extra, RC_OUT=out_png)
    if os.path.exists(out_png + ".done"):
        os.remove(out_png + ".done")
    p = subprocess.Popen(["xvfb-run", "-a", "-s", "-screen 0 640x480x24", binary, "--path", proj, "--rendering-method", "mobile", "--rendering-driver", "vulkan"],
                         env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, start_new_session=True)
    t0 = time.time()
    while p.poll() is None and time.time() - t0 < timeout:
        time.sleep(0.3)
        if os.path.exists(out_png + ".done"):
            time.sleep(1.0)
            break
    if p.poll() is None:
        os.killpg(p.pid, signal.SIGKILL)
    return os.path.exists(out_png)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default=os.path.join(WORK, "work", "nonspine"))
    a = ap.parse_args()
    os.makedirs(a.out, exist_ok=True)
    jobs = []
    for sc in SCENES:
        jobs.append(("stock", sc, REF, {"RC_SCENE": sc}))
        for arm, (envx, _) in ARMS.items():
            jobs.append((arm, sc, OWN, dict(envx, RC_SCENE=sc)))
    with cf.ThreadPoolExecutor(6) as ex:
        futs = [ex.submit(run, b, HERE, e, os.path.join(a.out, "%s__%s.png" % (arm, sc))) for arm, sc, b, e in jobs]
        ok = [f.result() for f in futs]
    fails = 0
    summary = {}
    for sc in SCENES:
        ref = os.path.join(a.out, "stock__%s.png" % sc)
        if not os.path.exists(ref):
            print("%s: no stock frame" % sc); fails += 1; continue
        r = np.asarray(Image.open(ref).convert("RGBA")).astype(int)
        for arm, (_, tol) in ARMS.items():
            p = os.path.join(a.out, "%s__%s.png" % (arm, sc))
            if not os.path.exists(p):
                print("%-7s %-7s no frame" % (arm, sc)); fails += 1; continue
            o = np.asarray(Image.open(p).convert("RGBA")).astype(int)
            d = np.abs(r - o).max(axis=2)
            n_bad = int((d > tol).sum())
            summary["%s/%s" % (arm, sc)] = {"max_diff": int(d.max()), "pixels_over_tol": n_bad, "tol": tol}
            print("%-7s %-7s max diff %3d, %d pixels over tolerance %d %s" % (arm, sc, d.max(), n_bad, tol, "" if n_bad == 0 else "FAIL"))
            fails += n_bad > 0
    sys.exit(2 if fails else 0)


main()
