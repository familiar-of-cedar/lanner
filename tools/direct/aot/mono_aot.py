#!/usr/bin/env python3
"""Mono AOT images (<Assembly>.dll.so, android-arm64) for Lanner Direct, from the user's own installed game.

  mono_aot.py --game DIR --pack DIR --cross DIR --ndk DIR --out DIR [--scope all|game|framework]
              [--mode normal|full|fullinterp] [--llvm] [--api 24] [--jobs 4] [--godotsharp FILE]
              [--aot-extra "k=v,k=v"] [--only A.dll B.dll] [--force]

  --game   the game's managed folder (data_sts2_*/): the game's own assemblies and their R2R/IL files
  --pack   root of the NuGet package Microsoft.NETCore.App.Runtime.Mono.android-arm64 (9.0.23: the runtime Direct embeds;
           its lib/net9.0 and native/System.Private.CoreLib.dll are the framework the images are compiled against)
  --cross  root of Microsoft.NETCore.App.Runtime.AOT.linux-x64.Cross.android-arm64 (same version: tools/mono-aot-cross)
  --ndk    an Android NDK root (r27 or r28): its clang is the assembler and linker (the package ships none)
  --out    output folder (must not be inside a git repository): <out>/aot/<Assembly>.dll.so, <out>/manifest.json, <out>/stage

The compile set is what Direct's launch folder will hold: the pack's framework (+ System.Private.CoreLib) and every
game assembly the pack does not have by name (game copies of framework names are NOT used: the pack's win, as in
Direct's launch folder). A Mono AOT image records the MVID of every assembly it inlined from, and the runtime
rejects the whole image (silently, falls back to JIT) if one of them differs on the device, so the folder compiled
against must be byte-for-byte the folder the device runs. --godotsharp substitutes the GodotSharp.dll Direct's kit
ships if it is not the game's own.

--no-relax matters: lld (NDK r26+) rewrites the ADRP+ADD of Mono's PLT entries into NOP+ADR, and the runtime's
PLT patcher (tramp-arm64.c, mono_arch_patch_plt_entry) asserts on the first lazy call. mono_aot_check.py tests for it.

Modes: normal = JIT fallback (default; what dotnet/runtime's Android AOT uses unless ForceFullAOT), full = no JIT at
all (anything not precompiled throws), fullinterp = full plus the interpreter as the fallback. --llvm turns on
the LLVM backend (slower build, faster code; needs llc/opt from the cross pack, which it ships).
'bind-to-runtime-version' is always passed: an image built by another Mono build is then refused with a log line
instead of being trusted. Deterministic (the 'deterministic' option fixes the AOTID); the manifest holds the SHA-256 of every input, the tool
versions and the flags, and a rerun with the same manifest does nothing (docs/direct/aot-2.md)."""
import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import time
from concurrent.futures import ThreadPoolExecutor

# dotnet/runtime v9.0.0 src/mono/msbuild/android/build/AndroidBuild.targets: the trampoline counts it passes
TRAMPOLINES = ["nimt-trampolines=2000", "ntrampolines=10000", "nrgctx-fetch-trampolines=256",
               "ngsharedvt-trampolines=4400", "nftnptr-arg-trampolines=4000", "nrgctx-trampolines=31000"]
RECIPE = 2  # bump when the compiler/linker flags change (2: ld --no-relax)
MODES = {"normal": [], "full": ["full"], "fullinterp": ["full", "interp"]}


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            h.update(block)
    return h.hexdigest()


def dlls(folder):
    return sorted(n for n in os.listdir(folder) if n.lower().endswith(".dll"))


def ndk_bin(ndk):
    return os.path.join(ndk, "toolchains", "llvm", "prebuilt", "linux-x86_64", "bin")


def ndk_revision(ndk):
    try:
        with open(os.path.join(ndk, "source.properties")) as f:
            return re.search(r"Pkg.Revision\s*=\s*(\S+)", f.read()).group(1)
    except (OSError, AttributeError):
        return "unknown"


def cross_version(cross):
    exe = os.path.join(cross, "tools", "mono-aot-cross")
    out = subprocess.run([exe, "--version"], stdout=subprocess.PIPE, text=True).stdout
    return out.splitlines()[0].strip()


def stage_set(args):
    """name -> source path of the folder Mono will see (pack framework + pack CoreLib + game-only assemblies)."""
    lib = os.path.join(args.pack, "runtimes", "android-arm64", "lib", "net9.0")
    native = os.path.join(args.pack, "runtimes", "android-arm64", "native")
    files = {n: os.path.join(lib, n) for n in dlls(lib)}
    files["System.Private.CoreLib.dll"] = os.path.join(native, "System.Private.CoreLib.dll")
    framework = set(files)
    game = set()
    for n in dlls(args.game):
        if n not in files:
            files[n] = os.path.join(args.game, n)
            game.add(n)
    if args.godotsharp:
        files["GodotSharp.dll"] = args.godotsharp
        game.add("GodotSharp.dll")
    return files, framework, game


def aot_args(args, name, outfile, temp):
    a = ["mtriple=aarch64-linux-android", "tool-prefix=%s/" % ndk_bin(args.ndk),
         "as-name=aarch64-linux-android%d-clang" % args.api, "as-options=-c -x assembler",
         "ld-name=aarch64-linux-android%d-clang" % args.api, "ld-options=-shared -fuse-ld=lld",
         "ld-flags=-Xlinker;-Bsymbolic;-Xlinker;--no-relax;-Xlinker;-z;-Xlinker;max-page-size=16384",
         "outfile=" + outfile, "temp-path=" + temp, "deterministic", "bind-to-runtime-version"] + MODES[args.mode] + TRAMPOLINES
    if args.llvm:
        a += ["llvm-path=" + os.path.join(args.cross, "tools"), "nodebug"]
    if args.aot_extra:
        a += args.aot_extra.split(",")
    return a


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    for k in ("game", "pack", "cross", "ndk", "out"):
        p.add_argument("--" + k, required=True)
    p.add_argument("--scope", default="all", choices=["all", "game", "framework"])
    p.add_argument("--mode", default="normal", choices=sorted(MODES))
    p.add_argument("--llvm", action="store_true")
    p.add_argument("--api", type=int, default=24)
    p.add_argument("--jobs", type=int, default=4)
    p.add_argument("--godotsharp")
    p.add_argument("--aot-extra", default="")
    p.add_argument("--only", nargs="*")
    p.add_argument("--no-strip", action="store_true", help="keep .symtab and DWARF (about 25%% bigger)")
    p.add_argument("--force", action="store_true")
    args = p.parse_args(argv)
    for k in ("game", "pack", "cross", "ndk", "out", "godotsharp"):
        if getattr(args, k):
            setattr(args, k, os.path.abspath(getattr(args, k)))
    here = os.path.realpath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", ".."))
    if os.path.realpath(args.out).startswith(here + os.sep):
        sys.exit("mono_aot: --out is inside this repository; compiled game code must stay out of it")

    files, framework, game = stage_set(args)
    todo = sorted({"all": files, "game": game, "framework": framework}[args.scope])
    if args.only:
        todo = [n for n in todo if n in args.only]
    cross = os.path.join(args.cross, "tools", "mono-aot-cross")
    manifest = {"recipe": RECIPE, "rid": "android-arm64", "mode": args.mode, "llvm": args.llvm, "api": args.api,
                "cross": cross_version(args.cross), "strip": not args.no_strip, "ndk": ndk_revision(args.ndk), "aot_extra": args.aot_extra,
                "inputs": {n: sha256(files[n]) for n in sorted(files)}, "compiled": todo}
    mpath = os.path.join(args.out, "manifest.json")
    aotdir = os.path.join(args.out, "aot")
    if not args.force and os.path.exists(mpath):
        with open(mpath) as f:
            old = json.load(f)
        for k in ("outputs", "failed", "seconds"):
            old.pop(k, None)
        if old == manifest and all(os.path.exists(os.path.join(aotdir, n + ".so")) for n in todo):
            print("mono_aot: up to date (%d images)" % len(todo))
            return 0
    stage = os.path.join(args.out, "stage")
    shutil.rmtree(stage, ignore_errors=True)
    for d in (stage, aotdir, os.path.join(args.out, "tmp"), os.path.join(args.out, "logs")):
        os.makedirs(d, exist_ok=True)
    if os.path.exists(mpath):
        os.unlink(mpath)
    for n, src in files.items():
        try:
            os.link(src, os.path.join(stage, n))
        except OSError:
            shutil.copyfile(src, os.path.join(stage, n))
    env = dict(os.environ, MONO_PATH=stage, MONO_ENV_OPTIONS="")

    def one(name):
        out = os.path.join(aotdir, name + ".so")
        temp = os.path.join(args.out, "tmp", name)
        os.makedirs(temp, exist_ok=True)
        cmd = [cross, "--debug"] + (["--llvm"] if args.llvm else []) + \
              ["--aot=" + ",".join(aot_args(args, name, out, temp)), name]
        t = time.time()
        r = subprocess.run(cmd, cwd=stage, env=env, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                           stderr=subprocess.STDOUT, text=True)
        with open(os.path.join(args.out, "logs", name + ".log"), "w") as f:
            f.write(r.stdout)
        shutil.rmtree(temp, ignore_errors=True)
        if r.returncode == 0 and not args.no_strip:
            # --strip-unneeded keeps .dynsym (mono_aot_file_info), which is all the runtime looks up by name
            s = subprocess.run([os.path.join(ndk_bin(args.ndk), "llvm-strip"), "--strip-unneeded", out],
                               stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
            if s.returncode:
                return name, s.returncode, time.time() - t, r.stdout + s.stdout
        return name, r.returncode, time.time() - t, r.stdout

    failed, seconds, t0 = {}, {}, time.time()
    with ThreadPoolExecutor(args.jobs) as pool:
        for name, code, secs, text in pool.map(one, todo):
            seconds[name] = round(secs, 1)
            if code:
                tail = [l for l in text.splitlines() if l.strip()][-3:]
                failed[name] = " | ".join(tail)[:400]
            print("mono_aot: %-48s %s %6.1fs" % (name, "ok" if not code else "FAILED", secs), flush=True)
    manifest["failed"] = failed
    manifest["seconds"] = seconds
    manifest["outputs"] = {n: sha256(os.path.join(aotdir, n + ".so")) for n in todo if n not in failed}
    with open(mpath, "w") as f:
        json.dump(manifest, f, indent=1, sort_keys=True)
    print("mono_aot: %d images, %d failed, %.0fs wall, %s" % (len(todo) - len(failed), len(failed),
                                                             time.time() - t0, aotdir))
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
