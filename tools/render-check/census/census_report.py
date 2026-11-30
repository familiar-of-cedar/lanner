#!/usr/bin/env python3
"""Aggregate census.cpp output into the feature table: feature, number of skeletons using it, supported yes/no/partly.

usage: census_report.py census.jsonl [--names skeletons.tsv] [--md out.md] [--json out.json]

SUPPORT is the stand-in's implementation status, decided by reading tools/native-engine/modules/native_compat
(skel/ core and spine_compat.cpp drawing). Keep it next to the code: a feature the data uses and that is "partly" or
"no" here is where artifacts are predicted. The sweep (compare.py) then measures what really differs.
"""
import json, sys, re, collections, argparse, os

Y, P, N = "yes", "partly", "no"
SUPPORT = {
    # bones
    "bone.inherit.normal": (Y, ""),
    "bone.inherit.onlyTranslation": (Y, ""),
    "bone.inherit.noRotationOrReflection": (Y, ""),
    "bone.inherit.noScale": (Y, ""),
    "bone.inherit.noScaleOrReflection": (Y, ""),
    "bone.shear": (Y, ""),
    "bone.negative_scale": (Y, ""),
    "bone.skin_required": (Y, ""),
    # slots
    "slot.blend.normal": (Y, ""),
    "slot.blend.additive": (Y, "CanvasItem add"),
    "slot.blend.multiply": (Y, "CanvasItem MUL; frames match the reference on the synthetic rig and on the 3 game skeletons"),
    "slot.blend.screen": (P, "drawn as additive (the canvas has no screen blend)"),
    "slot.two_color_tint": (P, "dark colour is parsed and animated but never reaches the draw; no pixel difference seen at the sampled poses of the 4 skeletons"),
    # attachments
    "attachment.region": (Y, ""),
    "attachment.mesh": (Y, ""),
    "attachment.mesh_weighted": (Y, ""),
    "attachment.linked_mesh": (Y, ""),
    "attachment.clipping": (Y, "CPU polygon clip (skel/clip.cpp)"),
    "attachment.path": (Y, "data for path constraints; not drawn (as in the reference)"),
    "attachment.point": (Y, "not drawn"),
    "attachment.bounding_box": (Y, "not drawn; but counted by get_bounds (see api check)"),
    "attachment.sequence": (Y, ""),
    # constraints
    "constraint.ik": (Y, ""),
    "constraint.ik.one_bone": (Y, ""),
    "constraint.ik.two_bone": (Y, ""),
    "constraint.ik.softness": (Y, ""),
    "constraint.ik.stretch": (Y, ""),
    "constraint.ik.compress": (Y, ""),
    "constraint.ik.uniform": (Y, ""),
    "constraint.transform": (Y, ""),
    "constraint.transform.world_absolute": (Y, ""),
    "constraint.transform.local_absolute": (Y, ""),
    "constraint.transform.world_relative": (P, "loader: relative transform constraints (approximated)"),
    "constraint.transform.local_relative": (P, "loader: relative transform constraints (approximated)"),
    "constraint.path": (Y, ""),
    "constraint.physics": (Y, "spring model; timing dependent"),
    "constraint.skin_required": (Y, ""),
    # timelines
    "timeline.physics_setting": (P, "all settings except the physics reset key"),
    "curve.bezier": (Y, ""),
    "event": (Y, ""),
    "skin.multiple": (Y, ""),
}
GROUPS = [
    ("Bones", "bone"), ("Slots, blend and tint", "slot"), ("Attachments", "attachment"),
    ("Constraints", "constraint"), ("Timelines", "timeline"), ("Other", "")]


def support_of(feature):
    if feature in SUPPORT:
        return SUPPORT[feature]
    if feature.startswith("constraint.path."):
        return (Y, "")
    if feature.startswith("timeline."):
        return (Y, "")
    return (Y, "")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("census")
    ap.add_argument("--names")
    ap.add_argument("--md")
    ap.add_argument("--json")
    ap.add_argument("--diff", help="feature_diff.json from the pixel sweep: adds a column with the skeletons that show a pixel difference")
    a = ap.parse_args()
    cats = {}
    if a.names:
        for line in open(a.names):
            p = line.rstrip("\n").split("\t")
            if len(p) >= 3:
                m = re.match(r"res://([^/]+)/([^/]+)/", p[1])
                cats[p[2].replace(".skel", "")] = (m.group(1) + "/" + m.group(2)) if m else "other"
    use = collections.defaultdict(list)
    total = 0
    unsupported = collections.defaultdict(list)
    bycat = collections.Counter()
    for line in open(a.census):
        r = json.loads(line)
        if "features" not in r:
            continue
        total += 1
        base = os.path.basename(r["file"]).split(".skel-")[0]
        bycat[cats.get(base, "other")] += 1
        for k, v in r["features"].items():
            if v > 0:
                use[k].append(base)
        for u in r["unsupported"]:
            unsupported[u].append(base)
    rows = []
    for f in sorted(use):
        s, note = support_of(f)
        rows.append({"feature": f, "skeletons": len(use[f]), "support": s, "note": note})
    diff = json.load(open(a.diff))["rows"] if a.diff else {}
    head = "| feature | skeletons using it (of %d) | supported | note |" % total
    out = [head + (" with a pixel difference |" if diff else ""), "|---|---:|---|---|" + ("---:|" if diff else "")]
    for title, prefix in GROUPS:
        for r in rows:
            f = r["feature"]
            grp = next((p for t, p in GROUPS if p and f.split(".")[0] == p), "")
            if grp != prefix:
                continue
            if f in ("animation", "bone", "slot", "skin", "constraint.ik.two_bone") and False:
                continue
            out.append("| `%s` | %d | %s | %s |%s" % (f, r["skeletons"], r["support"], r["note"], (" %d |" % diff[f][1]) if f in diff else ("" if not diff else " |")))
    for u, l in unsupported.items():
        out.append("| loader reports: %s | %d | partly | %s |" % (u, len(l), ", ".join(sorted(l)[:8])))
    txt = "\n".join(out)
    print(txt)
    print("\nby category:", dict(bycat))
    if a.md:
        open(a.md, "w").write(txt + "\n")
    if a.json:
        json.dump({"total": total, "rows": rows, "partly_or_no": {r["feature"]: sorted(use[r["feature"]]) for r in rows if r["support"] != Y}, "unsupported": unsupported}, open(a.json, "w"), indent=1)


main()
