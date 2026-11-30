#!/usr/bin/env python3
"""One command: sweep the owner's installed game against the stand-in and decide whether a phone run is worth starting.

  run_local.sh [--quick] [--full] [--update-baseline] [--skip-render] [--skip-nonspine] [--engine BIN]

Stages (each prints one line; everything lands under $RC_WORK/runs/<stamp>/ and in summary.json there):
  1 extract   skeleton list and raw skeleton files from the game's pack (once, cached)
  2 census    feature census of the pack's skeletons against what the stand-in implements
  3 dump      every animation, setup pose, multi-track overlay and ordered pair of animations (A to its end, then B), dumped
              from the reference runtime (the game's libspine_godot) and from our engine; numbers compared: attachments,
              draw order, bone world transforms, per-slot and skeleton bounds, get_global_bone_transform
  4 render    frames at 0, 50 and 99 percent of each animation plus every transition the dump flagged, both engines on
              lavapipe, pixel comparison (stray / missing / differs)
  5 nonspine  generated polygon / line / sprite / group scenes, unpatched stock engine against each of our canvas patches
  6 synthetic one tiny skeleton per feature, against the committed goldens (what CI runs)
Exit 0 when nothing is new beyond the baseline (RC_BASELINE, default $RC_WORK/baseline); 2 when a finding is new;
3 when a stage could not run. --update-baseline accepts what this run found. --quick runs a dozen skeletons (about 1 minute).

Needs: the game installed (never started), $RC_OWN_BIN (our engine: tools/native-engine/devloop/build.sh output, default
$RC_WORK/engines/own-fixed), python3 with numpy and pillow, a C++ compiler, xvfb and lavapipe. No GPU is used, no Steam.
"""
import argparse, json, os, shutil, subprocess, sys, time, glob

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.abspath(os.path.join(HERE, "..", ".."))
WORK = os.environ.get("RC_WORK", os.path.expanduser("~/projects/droiddeck/output/render-check"))
GAME = os.environ.get("RC_GAME_DIR", os.path.expanduser("~/.local/share/Steam/steamapps/common/Slay the Spire 2"))
OWN = os.environ.get("RC_OWN_BIN", os.path.join(WORK, "engines", "own-fixed"))
BASE = os.environ.get("RC_BASELINE", os.path.join(WORK, "baseline"))
QUICK = ["phrog_parasite", "queen", "sludge_spinner", "guardbot", "characterselect_defect", "vantom", "test_subject", "ceremonial_beast",
         "silent", "ironclad", "thieving_hopper", "axe_bot", "terror_eel", "architect", "infested_boss_explosion", "regent"]
env = dict(os.environ, RC_WORK=WORK, RC_GAME_DIR=GAME, RC_OWN_BIN=OWN, RC_REF_BIN=os.environ.get("RC_REF_BIN", os.path.join(WORK, "godot_ref")))
t_start = time.time()
stages = {}


def sh(cmd, **kw):
    return subprocess.run(cmd, env=env, **kw)


def stage(name, fn):
    t0 = time.time()
    try:
        r = fn()
    except Exception as e:  # a stage that cannot run is not a pass
        r = {"status": "error", "error": repr(e)}
    r["seconds"] = round(time.time() - t0, 1)
    stages[name] = r
    print("%-9s %-6s %5.0fs  %s" % (name, r.get("status"), r["seconds"], r.get("line", "")), flush=True)
    return r


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--quick", action="store_true"); ap.add_argument("--full", action="store_true")
    ap.add_argument("--update-baseline", action="store_true"); ap.add_argument("--skip-render", action="store_true"); ap.add_argument("--skip-nonspine", action="store_true")
    ap.add_argument("--engine")
    a = ap.parse_args()
    global OWN
    if a.engine:
        OWN = env["RC_OWN_BIN"] = os.path.abspath(a.engine)
    for p, what in ((GAME, "the game"), (OWN, "our engine (set RC_OWN_BIN or build with tools/native-engine/devloop/build.sh)")):
        if not os.path.exists(p):
            print("missing %s: %s" % (what, p)); sys.exit(3)
    os.makedirs(os.path.join(WORK, "engines"), exist_ok=True)
    ref = env["RC_REF_BIN"]
    if not os.path.exists(ref):
        shutil.copyfile(os.path.join(GAME, "SlayTheSpire2"), ref)  # the game's own engine binary, run from a scratch copy: no Steam
        os.chmod(ref, 0o755)
    run = os.path.join(WORK, "runs", time.strftime("%Y%m%d-%H%M%S"))
    os.makedirs(run, exist_ok=True)
    data = os.path.join(WORK, "data")
    os.makedirs(BASE, exist_ok=True)
    sweep = [sys.executable, os.path.join(HERE, "sweep.py")]

    def s_extract():
        if not os.path.exists(os.path.join(data, "skeletons.tsv")) or os.path.getmtime(os.path.join(data, "skeletons.tsv")) < os.path.getmtime(os.path.join(GAME, "SlayTheSpire2.pck")):
            sh(sweep + ["extract", "--out", data], check=True)
        n = sum(1 for _ in open(os.path.join(data, "skeletons.tsv")))
        with open(os.path.join(data, "list_all.tsv"), "w") as f:
            for l in open(os.path.join(data, "skeletons.tsv")):
                c = l.rstrip("\n").split("\t")
                f.write(c[0] + "\t" + c[1] + "\n")
        return {"status": "ok", "line": "%d skeleton resources" % n}

    def s_census():
        binp = os.path.join(WORK, "census_bin")
        core = os.path.join(REPO, "tools/native-engine/modules/native_compat/skel")
        sh(["c++", "-std=c++17", "-O1", "-I" + core, "-I" + os.path.dirname(core), "-fno-exceptions", "-o", binp, os.path.join(HERE, "census/census.cpp")] +
           [os.path.join(core, f) for f in ("json.cpp", "skel.cpp", "skel_json.cpp", "skel_binary.cpp", "atlas.cpp")], check=True)
        files = sorted(glob.glob(os.path.join(data, "skel", "*.spskel")))
        out = os.path.join(run, "census.jsonl")
        with open(out, "w") as f:
            sh([binp] + files, stdout=f, check=True)
        sh([sys.executable, os.path.join(HERE, "census/census_report.py"), out, "--names", os.path.join(data, "skeletons.tsv"), "--md", os.path.join(run, "census.md"), "--json", os.path.join(run, "census.json")], stdout=subprocess.DEVNULL, check=True)
        c = json.load(open(os.path.join(run, "census.json")))
        return {"status": "ok", "line": "%d skeletons; partly/no: %s" % (c["total"], ", ".join(sorted(c["partly_or_no"])))}

    keys = None
    lst = os.path.join(data, "list_all.tsv")
    if a.quick and not a.full:
        have = {l.split("\t")[0] for l in open(lst)} if os.path.exists(lst) else set()
        keys = ",".join(k for k in QUICK if k in have)

    def s_dump():
        d = os.path.join(run, "dump")
        sh(sweep + ["dump", "--list", lst, "--out", d, "--pairs"] + (["--only", keys] if keys else []), check=True)
        cmpd = sh([sys.executable, os.path.join(HERE, "compare.py"), d, "--top", "60", "--report", os.path.join(run, "dump-report.md"), "--summary", os.path.join(run, "dump-summary.json"),
                   "--baseline", os.path.join(BASE, "dump.ids.json")], stdout=subprocess.DEVNULL)
        s = json.load(open(os.path.join(run, "dump-summary.json")))
        if a.update_baseline:
            shutil.copyfile(os.path.join(run, "dump-summary.ids.json"), os.path.join(BASE, "dump.ids.json"))
        st = "ok" if cmpd.returncode == 0 or a.update_baseline else ("incomplete" if cmpd.returncode == 3 else "new")
        return {"status": st, "line": "%d skeletons, %d groups (%d new), by kind %s" % (s["skeletons_compared"], s["groups"], s["new_groups"], s["groups_by_kind"]),
                "summary": os.path.join(run, "dump-summary.json")}

    def s_render():
        d = os.path.join(run, "render")
        jobs = os.path.join(run, "jobs.tsv")
        sh([sys.executable, os.path.join(HERE, "make_jobs.py"), os.path.join(run, "dump"), "--out", jobs, "--summary", os.path.join(run, "dump-summary.json")] + (["--keys", keys] if keys else []), check=True, stdout=subprocess.DEVNULL)
        sh(sweep + ["render", "--list", lst, "--jobs", jobs, "--out", d], check=True, stdout=subprocess.DEVNULL)
        r = sh([sys.executable, os.path.join(HERE, "pixsweep.py"), d, "--out", os.path.join(run, "render-summary.json"), "--worst", "40", "--sbs-dir", os.path.join(run, "side-by-side"),
                "--known", os.path.join(BASE, "render.names.json")], stdout=subprocess.DEVNULL)
        s = json.load(open(os.path.join(run, "render-summary.json")))
        if a.update_baseline:
            json.dump(sorted(m["name"] for m in s["worst"] if m["verdict"] != "same") if False else sorted(x["name"] for x in json.load(open(os.path.join(run, "render-summary.json")))["worst"] if x["verdict"] != "same"), open(os.path.join(BASE, "render.names.json"), "w"))
        return {"status": "ok" if r.returncode == 0 or a.update_baseline else "new",
                "line": "%d renders: differs %d, stray %d, missing %d (%d new)" % (s["compared"], s["differs"], s["stray"], s["missing"], s["new_failures"])}

    def s_nonspine():
        r = sh([sys.executable, os.path.join(HERE, "nonspine/run.py"), "--out", os.path.join(run, "nonspine")], stdout=open(os.path.join(run, "nonspine.txt"), "w"))
        return {"status": "ok" if r.returncode == 0 else "new", "line": open(os.path.join(run, "nonspine.txt")).read().strip().splitlines()[-1] if r.returncode else "all arms within tolerance"}

    def s_synth():
        r = sh([sys.executable, os.path.join(HERE, "synth/check_synth.py"), "--out", os.path.join(run, "synthetic")], stdout=open(os.path.join(run, "synthetic.txt"), "w"))
        return {"status": "ok" if r.returncode == 0 else ("error" if r.returncode == 3 else "new"), "line": open(os.path.join(run, "synthetic.txt")).read().strip().splitlines()[-1]}

    bad = False
    for name, fn, skip in (("extract", s_extract, False), ("census", s_census, False), ("dump", s_dump, False), ("render", s_render, a.skip_render),
                           ("nonspine", s_nonspine, a.skip_nonspine), ("synthetic", s_synth, False)):
        if skip:
            continue
        r = stage(name, fn)
        bad |= r["status"] not in ("ok",)
    summary = {"seconds": round(time.time() - t_start, 1), "quick": bool(keys), "run_dir": run, "stages": stages, "ok": not bad}
    json.dump(summary, open(os.path.join(run, "summary.json"), "w"), indent=1)
    print("summary:", os.path.join(run, "summary.json"), "- total %.0fs" % summary["seconds"])
    sys.exit(0 if not bad else (3 if any(s["status"] in ("error", "incomplete") for s in stages.values()) else 2))


main()
