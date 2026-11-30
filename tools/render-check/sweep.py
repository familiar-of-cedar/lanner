#!/usr/bin/env python3
"""Run the render-check harness (harness/rc.gd) under the reference and the stand-in engine, in parallel chunks.

  sweep.py dump   --list LIST --out DIR [--pairs] [--only k1,k2] [--engines ref,own]
  sweep.py render --list LIST --jobs JOBS --out DIR [--engines ref,own]

LIST: lines  key<TAB>res://....tres   (game pack)  or  key<TAB>dir:/abs/dir   (synthetic: key.json|key.skel + key.atlas)
Environment (all optional, defaults for the lab desktop):
  RC_REF_BIN   stock Godot 4.5.1 that can load the game's libspine_godot            (default $RC_WORK/godot_ref)
  RC_OWN_BIN   our engine (devloop build, Vulkan, native_compat stand-in)            (default $RC_WORK/engines/own-fixed)
  RC_GAME_DIR  the owner's installed game (for the .pck and libspine_godot)          (default ~/.local/share/Steam/steamapps/common/Slay the Spire 2)
  RC_WORK      scratch directory (never in git)                                       (default <repo>/output/render-check or ~/projects/droiddeck/output/render-check)
  RC_JOBS      parallel processes                                                     (default: cpu count, max 12)
The reference needs no Steam: it is the game's own libspine_godot .so loaded as a GDExtension by a stock engine.
"""
import argparse, os, sys, shutil, subprocess, glob, json, tempfile, time, signal, concurrent.futures as cf

HERE = os.path.dirname(os.path.abspath(__file__))
WORK = os.environ.get("RC_WORK", os.path.expanduser("~/projects/droiddeck/output/render-check"))
GAME = os.environ.get("RC_GAME_DIR", os.path.expanduser("~/.local/share/Steam/steamapps/common/Slay the Spire 2"))
REF_BIN = os.environ.get("RC_REF_BIN", os.path.join(WORK, "godot_ref"))
OWN_BIN = os.environ.get("RC_OWN_BIN", os.path.join(WORK, "engines", "own-fixed"))
JOBS = int(os.environ.get("RC_JOBS", min(12, os.cpu_count() or 4)))


def project(kind):
    """A per-kind copy of the harness so the engine's .godot cache never lands in git."""
    d = os.path.join(WORK, "proj-" + kind)
    os.makedirs(os.path.join(d, ".godot"), exist_ok=True)
    for f in ("project.godot", "rc.gd", "rc.tscn"):
        shutil.copyfile(os.path.join(HERE, "harness", f), os.path.join(d, f))
    if kind == "ref":
        lib = os.path.join(GAME, "libspine_godot.linux.template_release.x86_64.so")
        with open(os.path.join(d, "spine.gdextension"), "w") as f:
            f.write('[configuration]\nentry_symbol = "spine_godot_library_init"\ncompatibility_minimum = "4.1"\n[libraries]\n'
                    'linux.release.x86_64 = "%s"\nlinux.debug.x86_64 = "%s"\n' % (lib, lib))
        with open(os.path.join(d, ".godot", "extension_list.cfg"), "w") as f:
            f.write("res://spine.gdextension\n")
    return d


def lvp():
    c = sorted(glob.glob("/usr/share/vulkan/icd.d/lvp_icd*.json"))
    return c[0] if c else ""


def size_args():
    return ["--resolution", os.environ["RC_SIZE"] + "x" + os.environ["RC_SIZE"]] if os.environ.get("RC_SIZE") else []


def cmd_for(kind, proj, mode="dump"):
    if kind == "ref":
        # The stock engine with the game's extension; the extension's own renderer path is GL (compatibility).
        # Dumps need no renderer. Renders use the same renderer as ours (mobile / Vulkan on lavapipe) so that the
        # remaining differences are the stand-in's, not the renderer's.
        return [REF_BIN, "--path", proj, "--headless"] if mode != "render" else \
            ["xvfb-run", "-a", REF_BIN, "--path", proj, "--rendering-method", "mobile", "--rendering-driver", "vulkan"] + size_args()
    return ["xvfb-run", "-a", OWN_BIN, "--path", proj, "--rendering-method", "mobile", "--rendering-driver", "vulkan"] + size_args()


def run_one(kind, proj, env_extra, log):
    env = dict(os.environ, **env_extra)
    env["VK_ICD_FILENAMES"] = lvp()  # never the desktop's GPU: it is shared with live services
    env["RC_MODE"] = env_extra.get("RC_MODE", "dump")
    if os.path.exists(os.path.join(GAME, "SlayTheSpire2.pck")) and "RC_PCK" not in env_extra:
        env["RC_PCK"] = os.path.join(GAME, "SlayTheSpire2.pck")
    sentinel = log + ".done"
    env["RC_DONE"] = sentinel
    if os.path.exists(sentinel):
        os.remove(sentinel)
    limit = int(os.environ.get("RC_TIMEOUT", "1800"))
    t0 = time.time()
    with open(log, "w") as lf:
        p = subprocess.Popen(cmd_for(kind, proj, env["RC_MODE"]), env=env, stdout=lf, stderr=subprocess.STDOUT, start_new_session=True)
        while p.poll() is None:
            time.sleep(0.3)
            if os.path.exists(sentinel):
                # Finished its work; give it a few seconds to exit by itself, then stop a hung teardown.
                for _ in range(40):
                    if p.poll() is not None:
                        break
                    time.sleep(0.25)
                if p.poll() is None:
                    os.killpg(p.pid, signal.SIGKILL)
                    p.wait()
                    return 0
            elif time.time() - t0 > limit:
                os.killpg(p.pid, signal.SIGKILL)
                p.wait()
                return -9
    return p.returncode


def read_list(path):
    return [l.rstrip("\n").split("\t") for l in open(path) if l.strip()]


def chunks(items, n):
    n = max(1, min(n, len(items)))
    return [items[i::n] for i in range(n)]


def dump(a):
    os.makedirs(a.out, exist_ok=True)
    items = read_list(a.list)
    if a.only:
        want = set(a.only.split(","))
        items = [i for i in items if i[0] in want]
    results = {}
    for kind in a.engines.split(","):
        proj = project(kind)
        tmp = tempfile.mkdtemp(prefix="rc-", dir=os.path.join(WORK, "tmp") if os.path.isdir(os.path.join(WORK, "tmp")) else None)
        futs = {}
        with cf.ThreadPoolExecutor(JOBS) as ex:
            for i, ch in enumerate(chunks(items, JOBS)):
                lst = os.path.join(tmp, "list%d.tsv" % i)
                with open(lst, "w") as f:
                    f.write("".join("\t".join(c) + "\n" for c in ch))
                out = os.path.join(tmp, "out%d.jsonl" % i)
                env = {"RC_LIST": lst, "RC_OUT": out, "RC_PAIRS": "1" if a.pairs else "0", "RC_MODE": "dump", "RC_SLOTB": "0" if a.no_slot_bounds else "1"}
                futs[ex.submit(run_one, kind, proj, env, os.path.join(tmp, "log%d.txt" % i))] = (i, out)
        merged = os.path.join(a.out, kind + ".jsonl")
        bad = []
        with open(merged, "w") as m:
            for fu, (i, out) in sorted(futs.items(), key=lambda kv: kv[1][0]):
                rc = fu.result()
                if rc != 0:
                    bad.append((i, rc))
                if os.path.exists(out):
                    m.write(open(out).read())
        # A chunk that died took only its remaining skeletons with it; rerun the missing ones one by one.
        have = set()
        for l in open(merged):
            try:
                have.add(json.loads(l)["k"])
            except Exception:
                pass
        missing = [i for i in items if i[0] not in have]
        for it in missing:
            lst = os.path.join(tmp, "one.tsv")
            open(lst, "w").write("\t".join(it) + "\n")
            out = os.path.join(tmp, "one.jsonl")
            if os.path.exists(out):
                os.remove(out)
            env = {"RC_LIST": lst, "RC_OUT": out, "RC_PAIRS": "1" if a.pairs else "0", "RC_MODE": "dump", "RC_SLOTB": "0" if a.no_slot_bounds else "1"}
            rc = run_one(kind, proj, env, os.path.join(tmp, "one.log"))
            with open(merged, "a") as m:
                if os.path.exists(out) and os.path.getsize(out):
                    m.write(open(out).read())
                else:
                    m.write(json.dumps({"k": it[0], "err": "engine exit %s" % rc}) + "\n")
        print(kind, "->", merged, "(%d chunks failed, %d skeletons rerun)" % (len(bad), len(missing)), flush=True)
        shutil.rmtree(tmp, ignore_errors=True)


def extract(a):
    """List the pack's skeleton resources and write its raw skeleton files (for the census) under a.out."""
    d = os.path.join(WORK, "proj-extract")
    os.makedirs(os.path.join(d, ".godot"), exist_ok=True)
    for f in ("project.godot", "l.gd", "l.tscn"):
        shutil.copyfile(os.path.join(HERE, "extract", f), os.path.join(d, f))
    lib = os.path.join(GAME, "libspine_godot.linux.template_release.x86_64.so")
    open(os.path.join(d, "spine.gdextension"), "w").write('[configuration]\nentry_symbol = "spine_godot_library_init"\ncompatibility_minimum = "4.1"\n[libraries]\nlinux.release.x86_64 = "%s"\nlinux.debug.x86_64 = "%s"\n' % (lib, lib))
    open(os.path.join(d, ".godot", "extension_list.cfg"), "w").write("res://spine.gdextension\n")
    os.makedirs(a.out, exist_ok=True)
    env = dict(os.environ, RC_PCK=os.path.join(GAME, "SlayTheSpire2.pck"), RC_OUT=a.out)
    subprocess.run([REF_BIN, "--path", d, "--headless"], env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=600)
    print("extracted ->", a.out)


def render(a):
    os.makedirs(a.out, exist_ok=True)
    jobs = [l for l in open(a.jobs) if l.strip()]

    def jname(l):
        c = l.rstrip("\n").split("\t")
        return c[4] if len(c) > 4 else "%s__%s__%s__%s" % (c[0], c[1], c[2], c[3])

    for kind in a.engines.split(","):
        proj = project(kind)
        tmp = tempfile.mkdtemp(prefix="rcr-")
        outd = os.path.join(a.out, kind)
        os.makedirs(outd, exist_ok=True)

        def go(lines, tag):
            jf = os.path.join(tmp, "jobs%s.tsv" % tag)
            open(jf, "w").write("".join(lines))
            env = {"RC_LIST": a.list, "RC_JOBS": jf, "RC_OUT": outd, "RC_MODE": "render"}
            return run_one(kind, proj, env, os.path.join(tmp, "log%s.txt" % tag))

        with cf.ThreadPoolExecutor(JOBS) as ex:
            codes = [f.result() for f in [ex.submit(go, ch, str(i)) for i, ch in enumerate(chunks(jobs, JOBS))]]
        # A skeleton that kills the engine takes the rest of its chunk with it: run what is missing in small batches,
        # and the one that still fails alone is reported, not retried.
        for rnd in range(3):
            missing = [l for l in jobs if not os.path.exists(os.path.join(outd, jname(l) + ".png"))]
            if not missing:
                break
            size = max(1, len(missing) // JOBS) if rnd == 0 else 1
            with cf.ThreadPoolExecutor(JOBS) as ex:
                list(ex.map(lambda ib: go(ib[1], "m%d_%d" % (rnd, ib[0])), enumerate([missing[i:i + size] for i in range(0, len(missing), size)])))
        left = [jname(l) for l in jobs if not os.path.exists(os.path.join(outd, jname(l) + ".png"))]
        print(kind, "render exit codes", codes, "->", outd, "; not rendered:", len(left), left[:8], flush=True)
        shutil.rmtree(tmp, ignore_errors=True)


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest="cmd", required=True)
    d = sub.add_parser("dump")
    d.add_argument("--list", required=True)
    d.add_argument("--out", required=True)
    d.add_argument("--pairs", action="store_true")
    d.add_argument("--only")
    d.add_argument("--no-slot-bounds", action="store_true")
    d.add_argument("--engines", default="ref,own")
    r = sub.add_parser("render")
    r.add_argument("--list", required=True)
    r.add_argument("--jobs", required=True)
    r.add_argument("--out", required=True)
    r.add_argument("--engines", default="ref,own")
    e = sub.add_parser("extract")
    e.add_argument("--out", required=True)
    a = ap.parse_args()
    {"dump": dump, "render": render, "extract": extract}[a.cmd](a)
