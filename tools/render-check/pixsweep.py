#!/usr/bin/env python3
"""Compare every render in DIR/ref with DIR/own (and optionally DIR/ref2, a second reference run, as the noise floor).

  pixsweep.py DIR [--out report.json] [--worst 30] [--sbs-dir DIR/sbs]

Files are matched by name. Prints a ranked table and writes the machine-readable summary. The verdict thresholds
are pixcmp.verdict()'s, raised to 3 x the largest difference found between two runs of the reference when ref2 exists.
Exit 2 when any render is "differs", "stray" or "missing".
"""
import os, sys, json, argparse, concurrent.futures as cf
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import pixcmp

ap = argparse.ArgumentParser()
ap.add_argument("dir"); ap.add_argument("--out"); ap.add_argument("--worst", type=int, default=30); ap.add_argument("--sbs-dir")
ap.add_argument("--known", help="json list of render names to treat as known differences (do not fail on them)")
a = ap.parse_args()
names = sorted(f[:-4] for f in os.listdir(os.path.join(a.dir, "ref")) if f.endswith(".png") and os.path.exists(os.path.join(a.dir, "own", f)))
known = set(json.load(open(a.known))) if a.known and os.path.exists(a.known) else set()
floor = {"mad": 0.0, "bad_frac": 0.0, "stray_px": 0, "missing_px": 0}
if os.path.isdir(os.path.join(a.dir, "ref2")):
    for n in names:
        p2 = os.path.join(a.dir, "ref2", n + ".png")
        if os.path.exists(p2):
            m = pixcmp.metrics(pixcmp.load(os.path.join(a.dir, "ref", n + ".png")), pixcmp.load(p2))
            if "error" not in m:
                for k in floor:
                    floor[k] = max(floor[k], m[k if k in m else k])


def one(n):
    m = pixcmp.metrics(pixcmp.load(os.path.join(a.dir, "ref", n + ".png")), pixcmp.load(os.path.join(a.dir, "own", n + ".png")))
    m["verdict"] = pixcmp.verdict(m, floor)
    m["name"] = n
    return m


with cf.ThreadPoolExecutor(8) as ex:
    res = list(ex.map(one, names))
rank = lambda m: (m["verdict"] in ("stray", "missing", "differs"), m.get("bad_frac", 0) + m.get("stray_px", 0) / 1e5 + m.get("missing_px", 0) / 1e5)
res.sort(key=rank, reverse=True)
bad = [m for m in res if m["verdict"] != "same" and m["name"] not in known]
summary = {"compared": len(res), "noise_floor": floor, "differs": sum(1 for m in res if m["verdict"] == "differs"),
           "stray": sum(1 for m in res if m["verdict"] == "stray"), "missing": sum(1 for m in res if m["verdict"] == "missing"),
           "errors": sum(1 for m in res if m["verdict"] == "error"), "new_failures": len(bad),
           "all_bad": [m["name"] for m in res if m["verdict"] != "same"], "worst": res[:a.worst]}
if a.out:
    json.dump(summary, open(a.out, "w"), indent=1)
print("compared %d renders; noise floor %s; differs %d, stray %d, missing %d, errors %d" % (len(res), floor, summary["differs"], summary["stray"], summary["missing"], summary["errors"]))
for m in res[:a.worst]:
    print("%-8s %-60s mad %.2f bad %.3f stray %d missing %d" % (m["verdict"], m["name"], m.get("mad", -1), m.get("bad_frac", -1), m.get("stray_px", -1), m.get("missing_px", -1)))
if a.sbs_dir:
    os.makedirs(a.sbs_dir, exist_ok=True)
    for m in res[:a.worst]:
        if m["verdict"] != "same":
            pixcmp.side_by_side(pixcmp.load(os.path.join(a.dir, "ref", m["name"] + ".png")), pixcmp.load(os.path.join(a.dir, "own", m["name"] + ".png")), os.path.join(a.sbs_dir, m["name"] + ".png"))
sys.exit(2 if bad else 0)
