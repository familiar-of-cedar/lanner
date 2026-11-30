#!/usr/bin/env python3
"""Lanner Direct: build the folder the engine runs the game's C# from (DROIDDECK_DIRECT_DOTNET_DIR).

    compose.py --game-dir DIR --kit KIT --out OUT [--machine arm64|x64] [--aot DIR] [--native FILE[:NAME]]...
               [--managed FILE[:NAME]]...

The reference for what the host activity does on the phone (DirectCompose.kt follows it), and what the
off-phone proofs use. OUT gets, as hard links where the filesystem allows and copies otherwise:

  * every file of the kit (tools/direct/engine/build_kit.sh): the .NET runtime, its framework assemblies and
    stock GodotSharp.dll. A kit file always wins over a game file of the same name, so the game's own framework
    copy (built for another runtime and OS) and its GodotSharp.dll (generated from the game's engine) stay out.
  * the game's other managed assemblies from data_<name>_windows_x86_64 or data_<name>_linuxbsd_x86_64 next to
    the pack, made portable as droiddeck-native-godot does (machine relabelled, Windows ReadyToRun code dropped
    so the image is plain IL). Nothing native is taken from the game: no Steam library, no extension libraries.
  * --managed FILE[:NAME]: a managed assembly that REPLACES the game's assembly of that name (the game's own is
    then not taken), made portable the same way. Squad D3's use: the Linux build of Steamworks.NET
    (tools/direct/steam/fetch-steamworks-net.sh), because the Windows depot's copy lays callback structs out
    with 8-byte packing and Valve's Linux library (and the shim) deliver them with 4-byte packing. The Linux build
    binds `steam_api`, so the shim must then be placed as libsteam_api.so. Refused if the game has no assembly
    of that name (a wrong file name must not be added silently).
  * --aot DIR: every `<Assembly>.dll.so` (Mono ahead-of-time image, squad D2) found there whose assembly is in OUT.
  * --native FILE[:NAME]: a native library placed as NAME (default: its own name), e.g. squad D3's
    libsteam_api.so shim as `--native shim.so:libsteam_api64.so`. compose never puts a Steam library there itself.
  * direct.properties: the game's runtimeconfig.json configProperties as key=value lines, which the engine hands
    to the runtime, plus any --property K=V.
  * direct-launch.json: what was done.

Game files are read and linked on this machine only; nothing here uploads or prints their contents.
"""
import argparse
import hashlib
import json
import os
import runpy
import shutil
import struct
import sys

REPO = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "..", ".."))
NG = runpy.run_path(os.path.join(REPO, "tools", "linuxfs", "overlay", "usr", "local", "bin", "droiddeck-native-godot"))
MACHINES = {"arm64": 0xAA64, "x64": 0x8664}
ENGINE_ASSEMBLIES = {"godotsharp.dll", "godotsharp.xml", "godotplugins.dll"}
PREINIT = "Lanner.Direct.PreInit"  # tools/direct/mono-init/preinit, in the kit; named in STARTUP_HOOKS
INPUT_FEEL = "Lanner.Direct.InputFeel"  # tools/direct/mono-init/inputfeel, in the kit; a startup hook only when asked for


def data_dir(game_dir):
    """(assembly name, folder) for the game's managed data folder, either depot."""
    hits = []
    for name in sorted(os.listdir(game_dir)):
        for suffix in ("_windows_x86_64", "_linuxbsd_x86_64"):
            if name.startswith("data_") and name.endswith(suffix) and os.path.isdir(os.path.join(game_dir, name)):
                hits.append((name[len("data_"):-len(suffix)], os.path.join(game_dir, name)))
    if len(hits) != 1:
        raise SystemExit("compose: expected one data_<name>_<platform>_x86_64 folder in %s, found %d" % (game_dir, len(hits)))
    return hits[0]


def portable(data, machine):
    """(bytes or None, note): the image as plain IL for `machine`; None when the file can be linked as it is."""
    info = NG["pe_info"](data)
    if info is None:
        return None, None
    r2r = info["ready_to_run"] and info["vtable_fixups"] == (0, 0)
    if not info["flags"] & NG["ILONLY"] and not r2r:
        raise NG["MixedMode"]("mixed-mode (native C++) assembly")
    relabel = info["machine"] in (0x8664, 0xAA64) and info["machine"] != machine
    if not relabel and not r2r:
        return None, None
    out = bytearray(data)
    notes = []
    if relabel:
        struct.pack_into("<H", out, info["machine_at"], machine)
        notes.append("machine %#x -> %#x" % (info["machine"], machine))
    if r2r:
        struct.pack_into("<I", out, info["flags_at"], (info["flags"] | NG["ILONLY"]) & ~NG["IL_LIBRARY"])
        struct.pack_into("<II", out, info["native_header_at"], 0, 0)
        for entry in (NG["EXCEPTION_DIRECTORY"], NG["BASE_RELOCATIONS"]):
            struct.pack_into("<II", out, info["directories_at"] + 8 * entry, 0, 0)
        notes.append("ReadyToRun code dropped (plain IL)")
    return bytes(out), ", ".join(notes)


def place(src, dst):
    if os.path.lexists(dst):
        os.unlink(dst)
    try:
        os.link(src, dst)
    except OSError:
        shutil.copy2(src, dst)


def compose(game_dir, kit, out, machine="arm64", aot=None, native=(), properties=(), managed=(), hooks=()):
    game_dir, kit, out = (os.path.abspath(p) for p in (game_dir, kit, out))
    asm, src_dir = data_dir(game_dir)
    if os.path.isdir(out):
        shutil.rmtree(out)
    os.makedirs(out)
    kit_names = sorted(n for n in os.listdir(kit) if os.path.isfile(os.path.join(kit, n)) and n != "kit.json")
    for n in kit_names:
        place(os.path.join(kit, n), os.path.join(out, n))
    kit_lower = {n.lower() for n in kit_names}
    taken, patched, skipped, mixed, cfg = [], {}, [], [], {}
    override = {}
    for spec in managed:
        path, _, name = spec.partition(":")
        override[(name or os.path.basename(path)).lower()] = os.path.abspath(path)
    replaced = {}
    for name in sorted(os.listdir(src_dir)):
        src = os.path.join(src_dir, name)
        low = name.lower()
        if not os.path.isfile(src):
            continue
        if low == asm.lower() + ".runtimeconfig.json":
            with open(src) as f:
                cfg = json.load(f)
            skipped.append(name)
        elif low in ENGINE_ASSEMBLIES or low in kit_lower or not NG["is_managed"](src):
            skipped.append(name)
        else:
            if low in override:
                replaced[name] = override.pop(low)
                src = replaced[name]
            with open(src, "rb") as f:
                data = f.read()
            try:
                fixed, note = portable(data, MACHINES[machine])
            except NG["MixedMode"]:
                if low == asm.lower() + ".dll":
                    raise SystemExit("compose: %s is a mixed-mode assembly" % name)
                mixed.append(name)
                skipped.append(name)
                continue
            if fixed is None:
                place(src, os.path.join(out, name))
            else:
                with open(os.path.join(out, name), "wb") as f:
                    f.write(fixed)
                patched[name] = note
            taken.append(name)
    if override:
        raise SystemExit("compose: --managed %s: the game has no such assembly in %s to replace" % (", ".join(sorted(override)), src_dir))
    if not os.path.isfile(os.path.join(out, asm + ".dll")):
        raise SystemExit("compose: the game's assembly %s.dll was not found in %s" % (asm, src_dir))
    aot_taken = []
    if aot:
        present = {n.lower() for n in os.listdir(out)}
        for n in sorted(os.listdir(aot)):
            if n.lower().endswith(".dll.so") and n[:-3].lower() in present:
                place(os.path.join(aot, n), os.path.join(out, n))
                aot_taken.append(n)
    natives = []
    for spec in native:
        path, _, name = spec.partition(":")
        name = name or os.path.basename(path)
        place(os.path.abspath(path), os.path.join(out, name))
        natives.append(name)
    props = dict((cfg.get("runtimeOptions") or {}).get("configProperties") or {})
    for kv in properties:
        k, _, v = kv.partition("=")
        props[k] = v
    # Our pre-init assembly, when the kit carries it, runs as a .NET startup hook before any game code
    # (docs/direct/mono-init-1.md). An explicit --property STARTUP_HOOKS=... (even empty) wins.
    if PREINIT.lower() + ".dll" in kit_lower:
        props.setdefault("STARTUP_HOOKS", PREINIT)
    # Further hooks of ours (the input buffer, docs/direct/input-3.md) follow it, each only when the kit carries it.
    for hook in hooks:
        if hook.lower() + ".dll" in kit_lower and hook not in props.get("STARTUP_HOOKS", "").split(":"):
            props["STARTUP_HOOKS"] = ":".join(h for h in (props.get("STARTUP_HOOKS", ""), hook) if h)
    with open(os.path.join(out, "direct.properties"), "w") as f:
        f.write("# Lanner Direct: handed to the .NET runtime at start (compose.py)\n")
        for k in sorted(props):
            v = props[k]
            f.write("%s=%s\n" % (k, ("true" if v else "false") if isinstance(v, bool) else v))
    # direct-assemblies.json (DirectCompose.kt writes the same): every managed assembly the runtime loads, sha256 and origin,
    # the input list for the AOT tool (images are valid only for byte-identical inputs).
    rows = []
    for n in sorted(os.listdir(out)):
        if n.lower().endswith(".dll"):
            with open(os.path.join(out, n), "rb") as fh:
                data = fh.read()
            origin = "override" if n in replaced else ("kit" if n.lower() in kit_lower else "game")
            rows.append({"name": n, "sha256": hashlib.sha256(data).hexdigest(), "size": len(data), "source": origin})
    with open(os.path.join(out, "direct-assemblies.json"), "w") as f:
        json.dump({"format": 1, "assemblies": rows}, f, indent=1)
    packs = sorted(n for n in os.listdir(game_dir) if n.lower().endswith(".pck"))
    report = {"assembly": asm, "data": out, "source": src_dir, "pack": os.path.join(game_dir, packs[0]) if packs else None,
              "machine": machine, "kit": kit, "kit_files": len(kit_names), "game_assemblies": taken, "patched": patched,
              "mixed_mode": mixed, "managed_replaced": sorted(replaced), "aot_images": aot_taken, "native": natives, "properties": props, "skipped": len(skipped)}
    with open(os.path.join(out, "direct-launch.json"), "w") as f:
        json.dump(report, f, indent=1)
    return report


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--game-dir", required=True)
    ap.add_argument("--kit", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--machine", choices=sorted(MACHINES), default="arm64")
    ap.add_argument("--aot")
    ap.add_argument("--native", action="append", default=[])
    ap.add_argument("--managed", action="append", default=[])
    ap.add_argument("--property", action="append", default=[])
    ap.add_argument("--hook", action="append", default=[], help="a further startup hook of the kit, by assembly name")
    a = ap.parse_args(argv)
    # the host's switch for the input buffer, honoured here too so the desktop harnesses compose as the phone does
    hooks = a.hook + ([INPUT_FEEL] if os.environ.get("DROIDDECK_DIRECT_INPUT_BUFFER") == "1" else [])
    r = compose(a.game_dir, a.kit, a.out, a.machine, a.aot, a.native, a.property, a.managed, hooks)
    print("compose: %s: %d kit files, %d game assemblies (%d made portable%s), %d ahead-of-time images, native %s -> %s" % (
        r["assembly"], r["kit_files"], len(r["game_assemblies"]), len(r["patched"]),
        ", replaced: " + ",".join(r["managed_replaced"]) if r["managed_replaced"] else "", len(r["aot_images"]),
        r["native"] or "none", r["data"]))
    return 0


if __name__ == "__main__":
    sys.exit(main())
