#!/usr/bin/env python3
"""Compare the two dumps written by sweep.py (reference = the game's runtime, own = our stand-in) and rank the differences.

  compare.py DIR [--baseline known.json] [--report report.md] [--summary summary.json] [--px 1.0] [--top 40]

Checks, per skeleton / animation sample / transition (A played to its end, then B):
  ATT     a slot shows a different attachment (a stray or a missing piece)             severity: always flagged
  ORDER   the draw order differs                                                       severity: always flagged
  SLOTB   world bounds of one slot (isolated with get_bounds) differ, or the slot is empty on one side
  BOUNDS  the skeleton's get_bounds() differs (the game places UI and death VFX from it)
  BONE    a bone's world transform differs (position, or the matrix columns scaled by the bone length scale)
  COLOR   slot colour differs
  API     get_bounds() / get_global_bone_transform() constant in one engine and animated in the other
Distances are reported in "px at 600": the distance as a share of the skeleton's own size, scaled to a creature drawn
600 px tall, which is roughly what a creature is on the phone. Tolerance --px (default 1.0).
Exit 0 when no finding exceeds tolerance beyond the baseline, 2 otherwise, 3 when a dump is incomplete.
"""
import argparse, json, math, os, sys, collections


def load(path):
    meta, recs, errs = {}, collections.defaultdict(dict), {}
    if not os.path.exists(path):
        return meta, recs, errs
    for l in open(path):
        try:
            r = json.loads(l)
        except Exception:
            continue
        if "err" in r:
            errs[r["k"]] = r["err"]
        elif r.get("meta"):
            meta[r["k"]] = r
        else:
            recs[r["k"]][(r["sc"], r.get("a"), r.get("b"), r.get("t"))] = r
    return meta, recs, errs


def size_of(m):
    b = m["data_bounds"]
    return max(abs(b[2]), abs(b[3]), 1.0)


def rect_delta(a, b):
    if not a and not b:
        return 0.0
    if not a or not b:
        return None  # one side empty
    return max(abs(a[0] - b[0]), abs(a[1] - b[1]), abs(a[0] + a[2] - b[0] - b[2]), abs(a[1] + a[3] - b[1] - b[3]))


def label(k):
    sc, a, b, t = k
    if sc == "pair":
        return "%s -> %s" % (a, b)
    if sc == "anim":
        return "%s @%ss" % (a, t)
    return sc


def compare_skeleton(key, mr, mo, rr, ro, px):
    S = size_of(mr)
    f = lambda d: d / S * 600.0  # to px at 600
    out = []
    bones, slots = mr["bones"], mr["slots"]
    if mr["bones"] != mo["bones"] or mr["slots"] != mo["slots"]:
        out.append(dict(kind="DATA", key=key, what="bone or slot names differ between the two loaders", sev=999.0))
    for k, a in rr.items():
        b = ro.get(k)
        if b is None:
            continue
        where = label(k)
        for i, (x, y) in enumerate(zip(a["slots"], b["slots"])):
            if x[0] != y[0]:
                ex = None
                sb = (b.get("sb") or {}).get(str(i)) or (a.get("sb") or {}).get(str(i))
                sev = 999.0
                out.append(dict(kind="ATT", key=key, where=where, slot=slots[i], ref=x[0] or "(none)", own=y[0] or "(none)", sev=sev, sb=sb))
            elif max(abs(x[j] - y[j]) for j in range(1, 5)) > 0.01:
                out.append(dict(kind="COLOR", key=key, where=where, slot=slots[i], ref=x[1:], own=y[1:], sev=f(S * 0.05)))
        if a["order"] != b["order"]:
            ds = [i for i, (p, q) in enumerate(zip(a["order"], b["order"])) if p != q]
            out.append(dict(kind="ORDER", key=key, where=where, first=slots[a["order"][ds[0]]] if ds else "?", n=len(ds), sev=500.0))
        # bones
        worst = (0.0, None)
        for i, (x, y) in enumerate(zip(a["bones"], b["bones"])):
            d = max(math.hypot(x[4] - y[4], x[5] - y[5]), 0)
            # matrix columns matter by how far they move a point at the bone's own scale of 100 units
            dm = 100.0 * max(abs(x[j] - y[j]) for j in range(4))
            dd = max(d, dm)
            if dd > worst[0]:
                worst = (dd, bones[i])
        if f(worst[0]) > px:
            out.append(dict(kind="BONE", key=key, where=where, bone=worst[1], units=round(worst[0], 3), sev=f(worst[0])))
        # bounds
        d = rect_delta(a["bounds"], b["bounds"])
        if d is None:
            out.append(dict(kind="BOUNDS", key=key, where=where, ref=a["bounds"], own=b["bounds"], sev=999.0, note="empty on one side"))
        elif f(d) > px:
            out.append(dict(kind="BOUNDS", key=key, where=where, ref=a["bounds"], own=b["bounds"], units=round(d, 3), sev=f(d)))
        # per-slot bounds
        sa, sb_ = a.get("sb") or {}, b.get("sb") or {}
        for i in set(sa) | set(sb_):
            if i not in sa or i not in sb_:
                # Present on one side only, and not already an attachment mismatch of that slot.
                if a["slots"][int(i)][0] == b["slots"][int(i)][0]:
                    out.append(dict(kind="SLOTB", key=key, where=where, slot=slots[int(i)], note="has bounds in %s only" % ("ref" if i in sa else "own"), sev=500.0))
                continue
            d = rect_delta(sa[i], sb_[i])
            if d and f(d) > px:
                out.append(dict(kind="SLOTB", key=key, where=where, slot=slots[int(i)], ref=sa[i], own=sb_[i], units=round(d, 3), sev=f(d)))
    return out


def api_check(key, mr, rr, ro, tol_flat=0.5, tol_move=2.0):
    """Per animation: is get_bounds()/get_global_bone_transform() flat in one engine and moving in the other?"""
    out = []
    anims = collections.defaultdict(list)
    for k in rr:
        if k[0] == "anim" and k in ro:
            anims[k[1]].append(k)
    for an, ks in anims.items():
        if len(ks) < 3:
            continue
        def rng(vals):
            return max(vals) - min(vals) if vals else 0.0
        # skeleton bounds
        for what, ext in (("get_bounds.x", lambda r: r["bounds"][0] if r["bounds"] else None), ("get_bounds.y", lambda r: r["bounds"][1] if r["bounds"] else None),
                          ("get_bounds.w", lambda r: r["bounds"][2] if r["bounds"] else None), ("get_bounds.h", lambda r: r["bounds"][3] if r["bounds"] else None)):
            va = [ext(rr[k]) for k in ks if ext(rr[k]) is not None]
            vb = [ext(ro[k]) for k in ks if ext(ro[k]) is not None]
            if len(va) != len(vb):
                out.append(dict(kind="API", key=key, anim=an, what=what, note="empty bounds in %s at some samples" % ("own" if len(vb) < len(va) else "ref"), sev=700.0))
                continue
            ra, rb = rng(va), rng(vb)
            if (ra < tol_flat and rb > tol_move) or (rb < tol_flat and ra > tol_move):
                out.append(dict(kind="API", key=key, anim=an, what=what, ref_range=round(ra, 2), own_range=round(rb, 2), sev=800.0))
        for bi, bn in enumerate(mr["bones"]):
            for c, cn in ((0, "x"), (1, "y")):
                va = [rr[k]["gbt"][bi][c] for k in ks]
                vb = [ro[k]["gbt"][bi][c] for k in ks]
                ra, rb = rng(va), rng(vb)
                if (ra < tol_flat and rb > tol_move) or (rb < tol_flat and ra > tol_move):
                    out.append(dict(kind="API", key=key, anim=an, what="get_global_bone_transform(%s).origin.%s" % (bn, cn), ref_range=round(ra, 2), own_range=round(rb, 2), sev=800.0))
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("dir")
    ap.add_argument("--baseline")
    ap.add_argument("--report")
    ap.add_argument("--summary")
    ap.add_argument("--px", type=float, default=1.0)
    ap.add_argument("--top", type=int, default=40)
    a = ap.parse_args()
    mr, rr, er = load(os.path.join(a.dir, "ref.jsonl"))
    mo, ro, eo = load(os.path.join(a.dir, "own.jsonl"))
    findings, incomplete = [], []
    for key in sorted(mr):
        if key in er or key in eo or key not in mo:
            incomplete.append((key, er.get(key) or eo.get(key) or "missing in own"))
            continue
        findings += compare_skeleton(key, mr[key], mo[key], rr[key], ro[key], a.px)
        findings += api_check(key, mr[key], rr[key], ro[key])
    for key in set(er) | set(eo):
        if key not in mr or key in er or key in eo:
            if (key, er.get(key) or eo.get(key) or "") not in incomplete:
                incomplete.append((key, er.get(key) or eo.get(key) or "no data"))
    known = set()
    if a.baseline and os.path.exists(a.baseline):
        known = set(json.load(open(a.baseline)))
    def ident(x):
        # A finding is identified without its numbers, so a baseline survives small drifts.
        return "|".join(str(x.get(c, "")) for c in ("kind", "key", "slot", "bone", "what", "anim"))
    for x in findings:
        x["id"] = ident(x)
        x["new"] = x["id"] not in known
    findings.sort(key=lambda x: -x["sev"])
    by_kind = collections.Counter(x["kind"] for x in findings)
    by_skel = collections.defaultdict(lambda: collections.Counter())
    for x in findings:
        by_skel[x["key"]][x["kind"]] += 1
    new = [x for x in findings if x["new"]]
    summary = {"skeletons_compared": len(mr) - len(incomplete), "incomplete": incomplete, "findings": len(findings), "new_findings": len(new),
               "by_kind": dict(by_kind), "skeletons_with_findings": len(by_skel), "tolerance_px_at_600": a.px,
               "worst": [{k: v for k, v in x.items() if k != "sb"} for x in findings[:a.top]]}
    if a.summary:
        json.dump(summary, open(a.summary, "w"), indent=1)
        json.dump([x["id"] for x in findings], open(os.path.splitext(a.summary)[0] + ".ids.json", "w"))
    lines = ["# render-check report", "", "compared %d skeletons; %d findings (%d not in the baseline); by kind: %s" % (
        summary["skeletons_compared"], len(findings), len(new), dict(by_kind)), "", "incomplete: %s" % (incomplete or "none"), "",
        "## Worst first", "", "| severity | kind | skeleton | where | detail |", "|---:|---|---|---|---|"]
    for x in findings[:a.top]:
        det = {k: v for k, v in x.items() if k not in ("kind", "key", "where", "sev", "id", "new", "sb")}
        lines.append("| %.1f | %s | %s | %s | %s |" % (x["sev"], x["kind"], x["key"], x.get("where", x.get("anim", "")), json.dumps(det)[:200]))
    lines += ["", "## Skeletons by number of findings", "", "| skeleton | findings |", "|---|---|"]
    for k, c in sorted(by_skel.items(), key=lambda kv: -sum(kv[1].values()))[:60]:
        lines.append("| %s | %s |" % (k, dict(c)))
    txt = "\n".join(lines) + "\n"
    if a.report:
        open(a.report, "w").write(txt)
    print(txt[:3000])
    sys.exit(3 if incomplete else (2 if new else 0))


main()
