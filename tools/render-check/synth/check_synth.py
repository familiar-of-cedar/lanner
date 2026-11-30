#!/usr/bin/env python3
"""Check the stand-in against goldens made from the reference runtime on the synthetic skeletons (what CI runs).

  check_synth.py [--out DIR] [--update-golden] [--engine BIN]

1. gen_synth.py writes the skeletons (binary 4.2, plus readable JSON) from the script: no data files in git.
2. golden/ref.jsonl.gz holds the numbers the game's own runtime (libspine_godot) produced for them; golden/png the frames
   it drew at 256 px. --update-golden remakes both (lab desktop only: needs the game's library), and golden/known.json /
   golden/known_png.json with what differs today (each entry is a bug of the stand-in, listed so CI fails on new ones).
3. our engine dumps the same numbers and frames; compare.py and pixsweep.py compare them.
Exit 0 clean, 2 a new difference, 3 could not run. A difference that is in known.json but has vanished is reported (fix it, then
shrink the list with --update-golden on the lab machine, or edit known.json).
"""
import argparse, gzip, json, os, shutil, subprocess, sys

HERE = os.path.dirname(os.path.abspath(__file__))
TOOL = os.path.dirname(HERE)
GOLD = os.path.join(HERE, "golden")
WORK = os.environ.get("RC_WORK", os.path.expanduser("~/projects/droiddeck/output/render-check"))


def run(cmd, **kw):
    return subprocess.run(cmd, env=dict(os.environ, RC_PCK="", RC_SIZE="256"), **kw)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default=os.path.join(WORK, "work", "synthetic"))
    ap.add_argument("--update-golden", action="store_true")
    ap.add_argument("--engine")
    a = ap.parse_args()
    if a.engine:
        os.environ["RC_OWN_BIN"] = os.path.abspath(a.engine)
    os.makedirs(a.out, exist_ok=True)
    sk = os.path.join(a.out, "skeletons")
    subprocess.run([sys.executable, os.path.join(HERE, "gen_synth.py"), sk], check=True, stdout=subprocess.DEVNULL)
    lst = os.path.join(sk, "list.tsv")
    sweep = [sys.executable, os.path.join(TOOL, "sweep.py")]
    dump = os.path.join(a.out, "dump")
    if a.update_golden:
        run(sweep + ["dump", "--list", lst, "--out", dump, "--pairs", "--engines", "ref"], check=True, stdout=subprocess.DEVNULL)
        os.makedirs(GOLD, exist_ok=True)
        with open(os.path.join(dump, "ref.jsonl"), "rb") as f, gzip.open(os.path.join(GOLD, "ref.jsonl.gz"), "wb", 9) as g:
            shutil.copyfileobj(f, g)
        jobs = os.path.join(a.out, "jobs.tsv")
        subprocess.run([sys.executable, os.path.join(TOOL, "make_jobs.py"), dump, "--out", jobs, "--fracs", "0.5", "--no-pairs"], check=True, stdout=subprocess.DEVNULL)
        shutil.copyfile(jobs, os.path.join(GOLD, "jobs.tsv"))
        run(sweep + ["render", "--list", lst, "--jobs", jobs, "--out", os.path.join(a.out, "render-ref"), "--engines", "ref"], check=True, stdout=subprocess.DEVNULL)
        png = os.path.join(GOLD, "png")
        shutil.rmtree(png, ignore_errors=True)
        shutil.copytree(os.path.join(a.out, "render-ref", "ref"), png)
    if not os.path.exists(os.path.join(GOLD, "ref.jsonl.gz")):
        print("no golden: run check_synth.py --update-golden on the lab desktop"); sys.exit(3)
    os.makedirs(dump, exist_ok=True)
    with gzip.open(os.path.join(GOLD, "ref.jsonl.gz"), "rb") as g, open(os.path.join(dump, "ref.jsonl"), "wb") as f:
        shutil.copyfileobj(g, f)
    r = run(sweep + ["dump", "--list", lst, "--out", dump, "--pairs", "--engines", "own"], stdout=subprocess.DEVNULL)
    if r.returncode or not os.path.exists(os.path.join(dump, "own.jsonl")):
        print("engine run failed"); sys.exit(3)
    known = os.path.join(GOLD, "known.json")
    c = subprocess.run([sys.executable, os.path.join(TOOL, "compare.py"), dump, "--top", "40", "--report", os.path.join(a.out, "report.md"), "--summary", os.path.join(a.out, "summary.json"), "--baseline", known], stdout=subprocess.DEVNULL)
    s = json.load(open(os.path.join(a.out, "summary.json")))
    if a.update_golden:
        shutil.copyfile(os.path.join(a.out, "summary.ids.json"), known)
    gone = sorted(set(json.load(open(known))) - set(json.load(open(os.path.join(a.out, "summary.ids.json"))))) if os.path.exists(known) else []
    # frames
    pix_bad = 0
    pix_line = "no frames"
    jobs = os.path.join(GOLD, "jobs.tsv")
    if os.path.exists(jobs):
        rr = os.path.join(a.out, "render")
        os.makedirs(os.path.join(rr, "ref"), exist_ok=True)
        shutil.rmtree(os.path.join(rr, "ref"))
        shutil.copytree(os.path.join(GOLD, "png"), os.path.join(rr, "ref"))
        run(sweep + ["render", "--list", lst, "--jobs", jobs, "--out", rr, "--engines", "own"], stdout=subprocess.DEVNULL)
        kn = os.path.join(GOLD, "known_png.json")
        p = subprocess.run([sys.executable, os.path.join(TOOL, "pixsweep.py"), rr, "--out", os.path.join(a.out, "render-summary.json"), "--worst", "40", "--sbs-dir", os.path.join(a.out, "side-by-side")] + (["--known", kn] if os.path.exists(kn) else []), stdout=subprocess.PIPE, text=True)
        ps = json.load(open(os.path.join(a.out, "render-summary.json")))
        if a.update_golden:
            json.dump(sorted(m["name"] for m in ps["worst"] if m["verdict"] != "same"), open(kn, "w"), indent=0)
            p.returncode = 0
        pix_bad = 0 if p.returncode == 0 else ps["new_failures"]
        pix_line = "%d frames, differs %d stray %d missing %d, %d new" % (ps["compared"], ps["differs"], ps["stray"], ps["missing"], ps["new_failures"])
    line = "synthetic: %d skeletons, %d finding groups (%d new), %d known now fixed; frames: %s" % (s["skeletons_compared"], s["groups"], s["new_groups"], len(gone), pix_line)
    print(line)
    if gone:
        print("fixed since the baseline (shrink golden/known.json):", gone[:10])
    bad = (c.returncode == 2 and not a.update_golden) or pix_bad
    sys.exit(3 if c.returncode == 3 else (2 if bad else 0))


main()
