#!/usr/bin/env python3
"""Lanner Direct: build an ASTC overlay pack for a Godot game whose pack carries BC (S3TC/BPTC) textures.

The phone's GPU has no BC formats, so the engine decodes every BC texture to RGBA8 at load: four times the
memory of BC3/BC7. This writes a second pack that holds only the game's .ctex textures re-encoded to ASTC, under
their own res:// paths. The Direct engine mounts it over the game's pack (DROIDDECK_DIRECT_OVERLAY_PACKS,
patches/direct_overlay_packs.py); the game's pack is only read. The overlay is derived from the game's files:
it stays on the machine that built it and on the owner's phone, and is never published.

    direct_texpack.py key   --pack <game>.pck
    direct_texpack.py build --pack <game>.pck --out-dir DIR [--tool droiddeck-ctex-astc] [--threads N]
                            [--effort 10|60|...] [--half-above PX] [--limit N]
    direct_texpack.py check --pack <game>.pck --overlay DIR/astc-<key>.pck

`key` prints the fingerprint of the pack's directory (every file's path, size and md5), which names the overlay:
`astc-<key>.pck` with `astc-<key>.json` beside it. The host uses an overlay only when its name matches the
installed pack's key, so a game update simply stops it being used. `build` runs on the owner's desktop
(tools/linuxfs/texpack/build.sh builds the converter) or inside the phone's Linux rootfs, where the converter is
/usr/local/bin/droiddeck-ctex-astc; it writes to a temporary name and renames, so a killed build leaves nothing
that would be mounted.
"""
import argparse
import hashlib
import json
import os
import struct
import subprocess
import sys
import time

FORMAT = 1  # of the overlay and its json; bump when the conversion changes
HEADER_SIZE = 40 + 16 * 4
DEFAULT_TOOL = "/usr/local/bin/droiddeck-ctex-astc"


def read_header(path):
    """(flags, absolute file base, absolute directory offset) of a standalone Godot 4 pack, format 3."""
    with open(path, "rb") as f:
        head = f.read(40)
    if len(head) < 40 or head[:4] != b"GDPC":
        raise ValueError("not a standalone Godot pack")
    version, _major, _minor, _patch, flags = struct.unpack("<5I", head[4:24])
    file_base, dir_offset = struct.unpack("<QQ", head[24:40])
    if version != 3:
        raise ValueError("pack format %d (only 3 is handled)" % version)
    if flags & 1:
        raise ValueError("encrypted directory")
    if flags & 4:
        raise ValueError("sparse bundle")
    return flags, file_base, dir_offset


def read_directory(path, dir_offset):
    """([(raw name bytes, offset, size, md5, flags)], the directory's own bytes)."""
    entries = []
    with open(path, "rb") as f:
        f.seek(dir_offset)
        count = struct.unpack("<I", f.read(4))[0]
        if count > 2_000_000:
            raise ValueError("implausible file count %d" % count)
        for _ in range(count):
            length = struct.unpack("<I", f.read(4))[0]
            if length > 4096:
                raise ValueError("bad directory entry after %d files" % len(entries))
            raw = f.read(length)
            offset, size = struct.unpack("<QQ", f.read(16))
            md5 = f.read(16)
            flags = struct.unpack("<I", f.read(4))[0]
            entries.append((raw, offset, size, md5, flags))
        end = f.tell()
        f.seek(dir_offset)
        blob = f.read(end - dir_offset)
    return entries, blob


def directory_bytes(entries):
    out = [struct.pack("<I", len(entries))]
    for raw, offset, size, md5, flags in entries:
        out.append(struct.pack("<I", len(raw)) + raw + struct.pack("<QQ", offset, size) + md5 + struct.pack("<I", flags))
    return b"".join(out)


def header_bytes(dir_offset):
    # File base 0: entry offsets are offsets into this file. Flag 2 is "offsets relative to the pack's start".
    return b"GDPC" + struct.pack("<5I", 3, 4, 5, 1, 2) + struct.pack("<QQ", 0, dir_offset) + b"\0" * 64


def padded_name(name):
    raw = name.encode("utf-8")
    return raw + b"\0" * (-len(raw) % 4)


def write_pack(path, files):
    """A standalone pack from [(res:// path, bytes)]; used for the tests' synthetic game pack."""
    entries = []
    with open(path, "wb") as f:
        f.write(header_bytes(0))
        for name, data in files:
            entries.append((padded_name(name), f.tell(), len(data), hashlib.md5(data).digest(), 0))
            f.write(data)
            f.write(b"\0" * (-f.tell() % 16))
        dir_offset = f.tell()
        f.write(directory_bytes(entries))
        f.seek(0)
        f.write(header_bytes(dir_offset))


def name_of(raw):
    return raw.rstrip(b"\0").decode("utf-8", "replace")


def pack_key(path):
    _, _, dir_offset = read_header(path)
    _, blob = read_directory(path, dir_offset)
    return hashlib.sha256(blob).hexdigest()[:16]


def build(args, run=subprocess.Popen):
    pack = args.pack
    flags, file_base, dir_offset = read_header(pack)
    entries, blob = read_directory(pack, dir_offset)
    key = hashlib.sha256(blob).hexdigest()[:16]
    jobs = [(i, file_base + offset, size) for i, (raw, offset, size, _md5, eflags) in enumerate(entries)
            if name_of(raw).endswith(".ctex") and not eflags & 3]
    if args.limit:
        jobs = jobs[:args.limit]
    os.makedirs(args.out_dir, exist_ok=True)
    final = os.path.join(args.out_dir, "astc-%s.pck" % key)
    tmp = final + ".building"
    with open(tmp, "wb") as f:
        f.write(header_bytes(0))
    threads = max(1, int(args.threads or 0) or max(1, (os.cpu_count() or 4) // 2))
    cmd = [args.tool, "--pack", pack, "--out", tmp, "--threads", str(threads), "--effort", str(args.effort),
           "--half-above", str(args.half_above or 0)]
    started = time.monotonic()
    proc = run(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
    out, _ = proc.communicate("".join("%d %d %d\n" % job for job in jobs))
    results = {}
    for line in out.splitlines():
        parts = line.split(" ")
        if len(parts) >= 2 and parts[0].isdigit():
            results[int(parts[0])] = parts[1:]
    if proc.returncode != 0 or len(results) != len(jobs):
        os.unlink(tmp)
        raise SystemExit("direct_texpack: the converter failed (exit %s, %d of %d answers)" % (proc.returncode, len(results), len(jobs)))
    overlay, kept, failed = [], {}, 0
    from_bytes = to_bytes = 0
    with open(tmp, "rb") as f:
        for i, _offset, size in jobs:
            r = results[i]
            if r[0] == "ok":
                out_offset, out_size = int(r[1]), int(r[2])
                f.seek(out_offset)
                overlay.append((entries[i][0], out_offset, out_size, hashlib.md5(f.read(out_size)).digest(), 0))
                from_bytes += size
                to_bytes += out_size
            elif r[0] == "keep":
                reason = " ".join(r[1:])
                kept[reason] = kept.get(reason, 0) + 1
            else:
                failed += 1
    with open(tmp, "r+b") as f:
        f.seek(0, os.SEEK_END)
        f.write(b"\0" * (-f.tell() % 16))
        new_dir = f.tell()
        f.write(directory_bytes(overlay))
        f.seek(0)
        f.write(header_bytes(new_dir))
        f.flush()
        os.fsync(f.fileno())
    summary = {"format": FORMAT, "key": key, "pack_size": os.path.getsize(pack), "textures": len(jobs), "converted": len(overlay),
               "kept": kept, "failed": failed, "from_bytes": from_bytes, "to_bytes": to_bytes, "overlay_size": os.path.getsize(tmp),
               "effort": float(args.effort), "half_above": int(args.half_above or 0), "threads": threads,
               "seconds": round(time.monotonic() - started, 1)}
    if not overlay:
        os.unlink(tmp)
        raise SystemExit("direct_texpack: nothing was converted (%s)" % json.dumps(summary))
    os.replace(tmp, final)
    with open(os.path.join(args.out_dir, "astc-%s.json" % key), "w") as f:
        json.dump(summary, f, indent=1)
        f.write("\n")
    print("direct_texpack: %s: %d of %d textures now ASTC (%.0f MB of BC data became %.0f MB), %d kept as they are, %d failed, %.0f s on %d threads"
          % (final, len(overlay), len(jobs), from_bytes / 1e6, to_bytes / 1e6, sum(kept.values()), failed, summary["seconds"], threads))
    return 0


def check(args):
    """The overlay belongs to this pack and every entry is a file the pack has, readable as a .ctex."""
    key = pack_key(args.pack)
    if os.path.basename(args.overlay) != "astc-%s.pck" % key:
        raise SystemExit("direct_texpack: %s is not this pack's overlay (the pack's key is %s)" % (args.overlay, key))
    _, _, dir_offset = read_header(args.pack)
    names = {raw for raw, *_ in read_directory(args.pack, dir_offset)[0]}
    _, base, odir = read_header(args.overlay)
    entries, _ = read_directory(args.overlay, odir)
    size = os.path.getsize(args.overlay)
    with open(args.overlay, "rb") as f:
        for raw, offset, length, md5, _flags in entries:
            if raw not in names:
                raise SystemExit("direct_texpack: %s is not a file of the pack" % name_of(raw))
            if base + offset + length > size:
                raise SystemExit("direct_texpack: %s lies outside the overlay" % name_of(raw))
            f.seek(base + offset)
            data = f.read(length)
            if data[:4] != b"GST2" or hashlib.md5(data).digest() != md5:
                raise SystemExit("direct_texpack: %s is damaged" % name_of(raw))
    print("direct_texpack: %s: %d textures, all files of the pack, all intact" % (args.overlay, len(entries)))
    return 0


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="command", required=True)
    k = sub.add_parser("key")
    k.add_argument("--pack", required=True)
    b = sub.add_parser("build")
    b.add_argument("--pack", required=True)
    b.add_argument("--out-dir", required=True)
    b.add_argument("--tool", default=DEFAULT_TOOL)
    b.add_argument("--threads", type=int, default=0)
    b.add_argument("--effort", default="60")
    b.add_argument("--half-above", type=int, default=0)
    b.add_argument("--limit", type=int, default=0, help="only the first N textures (a trial)")
    c = sub.add_parser("check")
    c.add_argument("--pack", required=True)
    c.add_argument("--overlay", required=True)
    args = ap.parse_args(argv)
    if args.command == "key":
        print(pack_key(args.pack))
        return 0
    if args.command == "build":
        return build(args)
    return check(args)


if __name__ == "__main__":
    sys.exit(main())
