#!/usr/bin/env python3
"""Precompiles (ReadyToRun, one version bubble) the game's managed assemblies from the user's own installed copy.

  precompile.py --game DIR --framework DIR --crossgen2 PATH --out DIR [--rid linux-arm64] [--mode bubble]
                [--mibc FILE] [--jobs 2] [--force]

DIR for --game is the game's managed data folder (the one holding the game's own dll and its runtimeconfig);
--framework is the Microsoft.NETCore.App folder of the runtime the images will run on (the kit's linux-arm64
framework on the phone; for a local x64 check, the same game folder). The game's assemblies are the dlls in --game
that --framework does not have by name. Output and manifest stay under --out, which must not be inside a git
repository: the images are derived from the game's code and are never published (docs/direct/aot-1.md).

Modes: single (each assembly alone), generics (plus the framework's generics over the game's types), bubble (one
version bubble of the game's assemblies and the framework: cross-assembly inlining and every generic
instantiation, the pick). The image only fits the exact files it was compiled against, so the manifest records
the SHA-256 of every input, the crossgen2 version, the flags and the profile; a rerun that finds the same
manifest and the same output files does nothing. Deterministic: same inputs, same flags, same bytes.

--mibc takes a .mibc profile made by dotnet-pgo from a pgo-trace.nettrace of a run (DROIDDECK_NATIVE_PGO_TRACE=1,
then nettrace_close.py, then `dotnet-pgo create-mibc`); it makes crossgen2 compile the methods the run used with
the profile's inlining and layout. On-device compilation needs only crossgen2 for the device's own arch (about
70 MB), the framework folder and about 2 GB free for the first run (see droiddeck-native-godot's native-r2r,
which does the single/generics/bubble modes after the first frame with DROIDDECK_NATIVE_R2R_MODE)."""
import argparse
import hashlib
import json
import os
import subprocess
import sys
from concurrent.futures import ThreadPoolExecutor

MODE_FLAGS = {"single": [],
              "generics": ["--non-local-generics-module", "*", "--opt-cross-module", "*"],
              "bubble": ["--inputbubble", "--compilebubblegenerics"]}


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            h.update(block)
    return h.hexdigest()


def dlls(folder):
    return sorted(n for n in os.listdir(folder) if n.lower().endswith(".dll"))


def crossgen_version(crossgen2):
    folder = os.path.dirname(os.path.abspath(crossgen2))
    for name in ("VERSION", "version.txt"):
        try:
            with open(os.path.join(folder, name)) as f:
                return f.read().strip()
        except OSError:
            pass
    return sha256(crossgen2)[:16]


def plan(args):
    game = [n for n in dlls(args.game) if n not in set(dlls(args.framework))]
    framework = dlls(args.framework)
    inputs = {n: sha256(os.path.join(args.game, n)) for n in game}
    refs = {n: sha256(os.path.join(args.framework, n)) for n in framework} if args.mode == "bubble" else {}
    manifest = {"rid": args.rid, "mode": args.mode, "crossgen2": crossgen_version(args.crossgen2),
                "mibc": sha256(args.mibc) if args.mibc else None, "inputs": inputs, "framework": refs}
    return game, manifest


def command(args, name):
    os_name, arch = args.rid.split("-", 1)
    refs = [os.path.join(args.framework, n) for n in dlls(args.framework)]
    refs += [os.path.join(args.game, n) for n in dlls(args.game) if n != name and n not in dlls(args.framework)]
    flags = ("--inputbubbleref", "-r") if args.mode == "bubble" else ("-r",)
    cmd = [args.crossgen2, os.path.join(args.game, name), "-o", os.path.join(args.out, name), "--targetos", os_name,
           "--targetarch", arch, "-O", "--parallelism", "1"] + MODE_FLAGS[args.mode]
    if args.mibc:
        cmd += ["--mibc", args.mibc]
    return cmd + [a for ref in refs for f in flags for a in (f, ref)]


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    p.add_argument("--game", required=True)
    p.add_argument("--framework", required=True)
    p.add_argument("--crossgen2", required=True)
    p.add_argument("--out", required=True)
    p.add_argument("--rid", default="linux-arm64", help="linux-arm64 (current native path), or the Android rid")
    p.add_argument("--mode", default="bubble", choices=sorted(MODE_FLAGS))
    p.add_argument("--mibc")
    p.add_argument("--jobs", type=int, default=2)
    p.add_argument("--force", action="store_true")
    args = p.parse_args(argv)
    here = os.path.realpath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", ".."))
    if os.path.realpath(args.out).startswith(here + os.sep):
        sys.exit("precompile: --out is inside this repository; compiled game code must stay out of it")
    game, manifest = plan(args)
    path = os.path.join(args.out, "manifest.json")
    if not args.force and os.path.exists(path):
        with open(path) as f:
            old = json.load(f)
        old.pop("outputs", None)
        if old == manifest and all(os.path.exists(os.path.join(args.out, n)) for n in game):
            print("precompile: up to date (%d assemblies, %s, %s)" % (len(game), args.rid, args.mode))
            return 0
    os.makedirs(args.out, exist_ok=True)
    if os.path.exists(path):
        os.unlink(path)

    def one(name):
        r = subprocess.run(command(args, name), stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                           stderr=subprocess.STDOUT, text=True)
        return name, r.returncode, r.stdout[-400:]

    failed = []
    with ThreadPoolExecutor(args.jobs) as pool:
        for name, code, tail in pool.map(one, game):
            print("precompile: %s %s" % (name, "ok" if code == 0 else "FAILED (exit %d): %s" % (code, tail)))
            if code:
                failed.append(name)
    if failed:
        return 1
    manifest["outputs"] = {n: sha256(os.path.join(args.out, n)) for n in game}
    with open(path, "w") as f:
        json.dump(manifest, f, indent=1, sort_keys=True)
    print("precompile: %d assemblies to %s" % (len(game), args.out))
    return 0


if __name__ == "__main__":
    sys.exit(main())
