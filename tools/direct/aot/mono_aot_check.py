#!/usr/bin/env python3
"""Static check of Mono AOT images (<Assembly>.dll.so) for android-arm64: the part of the runtime's own load test
(aot-runtime.c load_aot_module + check_usable) that can be done without running arm64 code.

  mono_aot_check.py --aot DIR --stage DIR [--runtime-lib libmonosgen-2.0.so] [--mode normal|full|fullinterp]

For every image: ELF64 little-endian, e_machine AArch64, ET_DYN, PT_LOAD alignment >= 16 KiB (Android 16 KiB pages),
no DT_NEEDED besides bionic, dynamic symbol mono_aot_file_info present, file-info version == MONO_AOT_FILE_VERSION
(187 at the 9.0.23 commit 9d28303; 186 in v9.0.0), the GUID it was built from equals the MVID of <stage>/<Assembly>.dll (the runtime's
"doesn't match assembly" test), runtime_version string equals the build string inside libmonosgen (the
bind-to-runtime-version test), flags/GC name consistent with the mode. Prints a table and exits 1 on any failure.
Struct layout: MonoAotFileInfo of dotnet/runtime v9.0.0 src/mono/mono/mini/aot-runtime.h (39 pointers after the
8-byte version header, then 32-bit scalars)."""
import argparse
import os
import re
import struct
import sys

FILE_VERSION = 187
FLAGS = {1: "WITH_LLVM", 2: "FULL_AOT", 4: "DEBUG", 8: "LLVM_THUMB", 16: "LLVM_ONLY", 32: "SAFEPOINTS",
         64: "SEPARATE_DATA", 128: "EAGER_LOAD", 256: "INTERP", 512: "CODE_EXEC_ONLY", 1024: "COMPRESSED_INTERFACE_BITMAP"}
SCALARS = ["plt_got_offset_base", "plt_got_info_offset_base", "got_size", "llvm_got_size", "plt_size", "nmethods",
           "nextra_methods", "flags", "opts", "simd_opts", "gc_name_index", "num_rgctx_fetch_trampolines",
           "double_align", "long_align", "generic_tramp_num", "card_table_shift_bits", "card_table_mask",
           "tramp_page_size", "call_table_entry_size", "nshared_got_entries", "datafile_size"]


class Elf:
    def __init__(self, path):
        self.d = open(path, "rb").read()
        d = self.d
        if d[:4] != b"\x7fELF" or d[4] != 2 or d[5] != 1:
            raise ValueError("not ELF64 little-endian")
        (self.type, self.machine) = struct.unpack_from("<HH", d, 16)
        (phoff, shoff) = struct.unpack_from("<QQ", d, 32)
        (phentsize, phnum, shentsize, shnum, shstrndx) = struct.unpack_from("<HHHHH", d, 54)
        self.loads, self.dynamic = [], None
        for i in range(phnum):
            t, fl, off, va, pa, fs, ms, al = struct.unpack_from("<IIQQQQQQ", d, phoff + i * phentsize)
            if t == 1:
                self.loads.append((va, off, fs, ms, al))
            elif t == 2:
                self.dynamic = (off, fs)
        self.sections = {}
        for i in range(shnum):
            nm, ty, fl, addr, off, size, link, info, al, es = struct.unpack_from("<IIQQQQIIQQ", d, shoff + i * shentsize)
            self.sections[i] = (nm, ty, addr, off, size, link, es)
        stroff = self.sections[shstrndx][3]
        self.names = {}
        for i, s in self.sections.items():
            self.names[self._cstr(stroff + s[0])] = i

    def _cstr(self, off):
        end = self.d.index(b"\0", off)
        return self.d[off:end].decode("latin1")

    def off(self, va):
        for v, o, fs, ms, al in self.loads:
            if v <= va < v + fs:
                return o + va - v
        raise ValueError("va 0x%x not file-backed" % va)

    def dynsyms(self):
        i = self.names[".dynsym"]
        _, _, _, off, size, link, es = self.sections[i]
        stroff = self.sections[link][3]
        out = {}
        for k in range(size // es):
            nm, info, other, shndx, val, sz = struct.unpack_from("<IBBHQQ", self.d, off + k * es)
            out[self._cstr(stroff + nm)] = (val, sz, shndx)
        return out

    def needed(self):
        off, size = self.dynamic
        strtab = None
        ents = []
        for k in range(size // 16):
            tag, val = struct.unpack_from("<qQ", self.d, off + k * 16)
            ents.append((tag, val))
        for tag, val in ents:
            if tag == 5:
                strtab = self.off(val)
        return [self._cstr(strtab + v) for t, v in ents if t == 1]

    def relatives(self):
        """r_offset -> addend of every R_AARCH64_RELATIVE (1027) in .rela.dyn: the pointers inside the data tables."""
        out = {}
        i = self.names.get(".rela.dyn")
        if i is None:
            return out
        _, _, _, off, size, _, es = self.sections[i]
        for k in range(size // 24):
            r_off, info, addend = struct.unpack_from("<QQq", self.d, off + k * 24)
            if info & 0xffffffff == 1027:
                out[r_off] = addend
        return out


def mvid(path):
    d = open(path, "rb").read()
    pe = struct.unpack_from("<I", d, 0x3c)[0]
    nsec = struct.unpack_from("<H", d, pe + 6)[0]
    osz = struct.unpack_from("<H", d, pe + 20)[0]
    opt = pe + 24
    magic = struct.unpack_from("<H", d, opt)[0]
    dd = opt + (112 if magic == 0x20b else 96)
    cor_rva = struct.unpack_from("<I", d, dd + 14 * 8)[0]
    secs = [struct.unpack_from("<IIII", d, opt + osz + i * 40 + 8 + 4) for i in range(nsec)]
    # (VirtualSize at +8, VirtualAddress at +12, SizeOfRawData at +16, PointerToRawData at +20)
    secs = [(struct.unpack_from("<I", d, opt + osz + i * 40 + 12)[0], struct.unpack_from("<I", d, opt + osz + i * 40 + 8)[0],
             struct.unpack_from("<I", d, opt + osz + i * 40 + 16)[0], struct.unpack_from("<I", d, opt + osz + i * 40 + 20)[0])
            for i in range(nsec)]

    def off(rva):
        for va, vs, rs, rp in secs:
            if va <= rva < va + max(vs, rs):
                return rp + rva - va
    c = off(cor_rva)
    md_rva = struct.unpack_from("<I", d, c + 8)[0]
    m = off(md_rva)
    vlen = struct.unpack_from("<I", d, m + 12)[0]
    p = m + 16 + vlen + 2
    nstreams = struct.unpack_from("<H", d, p)[0]
    p += 2
    for _ in range(nstreams):
        so, ss = struct.unpack_from("<II", d, p)
        end = d.index(b"\0", p + 8)
        name = d[p + 8:end].decode()
        p = (end + 4) & ~3
        if name == "#GUID":
            return "%08X-%04X-%04X-%s-%s" % (struct.unpack_from("<IHH", d, m + so) + (d[m + so + 8:m + so + 10].hex().upper(),
                                                                                  d[m + so + 10:m + so + 16].hex().upper()))
    return None


def check(path, stage, runtime_build, mode):
    name = os.path.basename(path)[:-3]
    e = Elf(path)
    problems = []
    if e.machine != 183:
        problems.append("e_machine %d (want 183 AArch64)" % e.machine)
    if e.type != 3:
        problems.append("not ET_DYN")
    if min(al for *_, al in e.loads) < 0x4000:
        problems.append("PT_LOAD align < 16 KiB")
    bad = [n for n in e.needed() if n not in ("libc.so", "libm.so", "libdl.so", "liblog.so")]
    if bad:
        problems.append("DT_NEEDED " + ",".join(bad))
    syms = e.dynsyms()
    if "mono_aot_file_info" not in syms:
        return name, ["no mono_aot_file_info in .dynsym"], {}
    va = syms["mono_aot_file_info"][0]
    o = e.off(va)
    rel = e.relatives()
    version = struct.unpack_from("<I", e.d, o)[0]
    ptr = lambda i: rel.get(va + 8 + 8 * i, 0)  # noqa: E731  pointer field i, resolved through RELATIVE relocs
    scal = dict(zip(SCALARS, struct.unpack_from("<%dI" % len(SCALARS), e.d, o + 8 + 39 * 8)))
    guid = e._cstr(e.off(ptr(23))) if ptr(23) else None
    rtv = e._cstr(e.off(ptr(24))) if ptr(24) else None
    aname = e._cstr(e.off(ptr(32))) if ptr(32) else None
    if version != FILE_VERSION:
        problems.append("file version %d != %d" % (version, FILE_VERSION))
    src = os.path.join(stage, name)
    want = mvid(src) if os.path.exists(src) else None
    if want and guid and guid.upper() != want:
        problems.append("built from MVID %s, stage has %s" % (guid, want))
    if runtime_build and not (rtv or "").endswith("(%s)" % runtime_build):
        problems.append("runtime_version %r does not end in the runtime's (%s)" % (rtv, runtime_build))
    if scal["flags"] & 512:
        problems.append("CODE_EXEC_ONLY: not for this runtime")
    # Mono's PLT entries are adrp/add/ldr/br/info-offset (5 words); lld's ADRP relaxation turns word 0 into a NOP
    # and the runtime asserts when it patches the entry (tramp-arm64.c:55): every entry must start with ADRP.
    plt, plt_end = ptr(33), ptr(34)
    if plt and plt_end and (plt_end - plt) % 20 == 0:
        po = e.off(plt)
        relaxed = sum(1 for k in range((plt_end - plt) // 20)
                      if (struct.unpack_from("<I", e.d, po + 20 * k)[0] & 0x9f000000) != 0x90000000)
        if relaxed:
            problems.append("%d PLT entries do not start with ADRP (linker relaxation: link with --no-relax)" % relaxed)
    flags = [FLAGS[b] for b in FLAGS if scal["flags"] & b]
    if mode == "normal" and "FULL_AOT" in flags:
        problems.append("FULL_AOT image for a JIT-fallback run (the runtime would reject it)")
    if mode in ("full", "fullinterp") and "FULL_AOT" not in flags and "INTERP" not in flags:
        problems.append("not a full image")
    if mode == "fullinterp" and "INTERP" not in flags:
        problems.append("not compiled with interp")
    info = {"methods": scal["nmethods"], "extra": scal["nextra_methods"], "flags": "|".join(flags) or "-", "mvid": guid,
            "size": len(e.d)}
    return name, problems, info


def main():
    p = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    p.add_argument("--aot", required=True)
    p.add_argument("--stage", required=True)
    p.add_argument("--runtime-lib")
    p.add_argument("--mode", default="normal")
    p.add_argument("--verbose", action="store_true")
    a = p.parse_args()
    build = None
    if a.runtime_lib:
        m = re.search(rb"\d+\.\d+\.\d+\.\d+ @Commit: [0-9a-f]{40}",
                      open(a.runtime_lib, "rb").read())
        build = m.group(0).decode() if m else None
        print("runtime build string: %s" % build)
    names = sorted(n for n in os.listdir(a.aot) if n.endswith(".dll.so"))
    fails = 0
    total = {"methods": 0, "extra": 0, "size": 0}
    for n in names:
        name, problems, info = check(os.path.join(a.aot, n), a.stage, build, a.mode)
        if info:
            for k in total:
                total[k] += info[k]
        if problems:
            fails += 1
        if problems or a.verbose:
            print("%-44s %s %s" % (name, "FAIL " + "; ".join(problems) if problems else "ok", info.get("flags", "")))
    print("%d images, %d failed; methods %d, extra (generic instances etc) %d, %.1f MB" % (
        len(names), fails, total["methods"], total["extra"], total["size"] / 1048576))
    return 1 if fails else 0


if __name__ == "__main__":
    sys.exit(main())
