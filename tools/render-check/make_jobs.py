#!/usr/bin/env python3
"""Build a render job list for sweep.py render from the dumps (so views and poses come from the numbers).

  make_jobs.py DIR [--keys k1,k2] [--pairs-for-flagged SUMMARY] [--samples 3] [--out jobs.tsv]

Per skeleton: each animation at the samples the dump has (0, 50 %, 99 %), and every transition the comparison flagged
(attachment or draw order mismatch), sampled 0.1 s after the switch. The view rectangle of a skeleton is the union
of the reference's bounds over every sample the dump holds, plus the data's own bounds, with 10 % margin.
"""
import json, sys, argparse, collections, os, re

ap = argparse.ArgumentParser()
ap.add_argument("dir"); ap.add_argument("--keys"); ap.add_argument("--summary"); ap.add_argument("--out", required=True)
ap.add_argument("--fracs", default="0,0.5,0.99,1.3"); ap.add_argument("--no-pairs", action="store_true")
a = ap.parse_args()
safe = lambda n: re.sub(r"[^A-Za-z0-9_.-]", "_", n)
want = set(a.keys.split(",")) if a.keys else None
views, anims, datar = {}, collections.defaultdict(list), {}
for l in open(os.path.join(a.dir, "ref.jsonl")):
    try:
        r = json.loads(l)
    except Exception:
        continue
    k = r.get("k")
    if want and k not in want:
        continue
    if r.get("meta"):
        b = r["data_bounds"]
        views[k] = [b[0], -(b[1] + b[3]), b[2], b[3]]
        datar[k] = list(views[k])
        anims[k] = r["anims"]
    elif r.get("bounds"):
        x, y, w, h = r["bounds"]
        v = views.setdefault(k, [x, y, w, h])
        x0, y0 = min(v[0], x), min(v[1], y)
        x1, y1 = max(v[0] + v[2], x + w), max(v[1] + v[3], y + h)
        # keep a runaway sample from shrinking everything: cap at 3 times the data size
        views[k] = [x0, y0, x1 - x0, y1 - y0]
flagged = collections.defaultdict(set)
if a.summary:
    for key, where in json.load(open(a.summary)).get("flagged_transitions", []):
        flagged[key].add(where)
out = []
for k, v in views.items():
    if want and k not in want:
        continue
    x, y, w, h = v
    dx, dy, dw, dh = datar.get(k, v)
    # Clamp a runaway sample to 2 data sizes around the data's centre.
    x0, y0 = max(x, dx + dw / 2 - 1.5 * dw - 0.5 * dw), max(y, dy + dh / 2 - 1.5 * dh - 0.5 * dh)
    x1, y1 = min(x + w, dx + dw / 2 + 2.0 * dw), min(y + h, dy + dh / 2 + 2.0 * dh)
    x, y, w, h = x0, y0, x1 - x0, y1 - y0
    mx, my = 0.05 * w, 0.05 * h
    view = [x - mx, y - my, w + 2 * mx, h + 2 * my]
    n = 0
    for name, dur in anims.get(k, []):
        for frac in [float(x) for x in a.fracs.split(",")]:
            out.append((k, name, "-", round(dur * frac, 3), safe("%s__%s__%s" % (k, name, int(frac * 100))), view)); n += 1
    # One transition per flagged (skeleton, A) is enough to see it: cap the count so a sweep over everything stays short.
    seen_a = set()
    for wh in ([] if a.no_pairs else sorted(flagged.get(k, []))):
        if wh.split(" -> ")[0] in seen_a:
            continue
        seen_a.add(wh.split(" -> ")[0])
        A, B = wh.split(" -> ")
        out.append((k, A, B, 0.1, safe("%s__%s_to_%s" % (k, A, B)), view))
open(a.out, "w").write("".join("\t".join(str(c) for c in (k, A, B, t, name, *view)) + "\n" for k, A, B, t, name, view in out))
print(len(out), "jobs for", len({o[0] for o in out}), "skeletons")
