#!/usr/bin/env python3
"""Which Steamworks calls a .NET game makes, read from its assemblies' metadata and IL (nothing is run).

  usage_scan.py GAME_DATA_DIR [--json OUT]

GAME_DATA_DIR holds the game's managed DLLs and its Steamworks.NET.dll. Needs `pip install dnfile dncil`.
Output: the P/Invoke table of Steamworks.NET (the binding path), the Steamworks.NET methods each game assembly
calls with their callers, the flat functions those reach, and the Steamworks types (callbacks) it names.
"""
import json
import os
import sys
from collections import defaultdict

import dnfile
from dncil.cil.body import CilMethodBody
from dncil.cil.body.reader import CilMethodBodyReaderBase
from dncil.cil.error import MethodBodyFormatError
from dncil.clr.token import Token, StringToken, InvalidToken


class Reader(CilMethodBodyReaderBase):
    def __init__(self, pe, rva):
        self.data = pe.__data__
        self.pos = pe.get_offset_from_rva(rva)

    def read(self, n):
        out = bytes(self.data[self.pos:self.pos + n])
        self.pos += n
        return out

    def tell(self):
        return self.pos

    def seek(self, pos):
        self.pos = pos
        return pos


def type_name(row):
    ns = str(getattr(row, "TypeNamespace", "") or "")
    return (ns + "." if ns else "") + str(row.TypeName)


def calls_in(pe, method):
    if not method.Rva:
        return []
    try:
        body = CilMethodBody(Reader(pe, method.Rva))
    except (MethodBodyFormatError, Exception):
        return []
    out = []
    for insn in body.instructions:
        op = insn.operand
        if isinstance(op, Token) and not isinstance(op, (StringToken, InvalidToken)):
            out.append((insn.opcode.name, op.table, op.rid))
    return out


def load(path):
    pe = dnfile.dnPE(path)
    t = pe.net.mdtables
    owner = {}
    if t.TypeDef:
        rows = t.TypeDef.rows
        for i, td in enumerate(rows):
            for m in td.MethodList:
                owner[m.row_index] = type_name(td)
    return pe, t, owner


def memberref_parent(t, mr):
    parent = mr.Class.row if mr.Class else None
    if parent is None:
        return None, None
    table = mr.Class.table.name if mr.Class.table else ""
    if table == "TypeRef":
        scope = parent.ResolutionScope.row if parent.ResolutionScope else None
        asm = str(getattr(scope, "Name", "")) if scope is not None else ""
        return asm, type_name(parent)
    if table == "TypeSpec":
        return "?spec", "<generic>"
    if table == "TypeDef":
        return "", type_name(parent)
    return None, None


def main():
    data = sys.argv[1]
    out_json = sys.argv[sys.argv.index("--json") + 1] if "--json" in sys.argv else None
    sw_path = os.path.join(data, "Steamworks.NET.dll")
    pe, t, owner = load(sw_path)

    # 1. binding path: every P/Invoke Steamworks.NET declares
    pinvoke = {}
    modules = defaultdict(int)
    for im in t.ImplMap.rows:
        m = im.MemberForwarded.row
        pinvoke[m and im.MemberForwarded.row_index] = str(im.ImportName)
        modules[str(im.ImportScope.row.Name)] += 1
    names = sorted(set(pinvoke.values()))
    print(f"Steamworks.NET: {len(names)} P/Invoke entry points; modules {dict(modules)}")
    kinds = defaultdict(int)
    for n in names:
        kinds["SteamAPI_I*" if n.startswith("SteamAPI_ISteam") else n.split("_")[0]] += 1
    print("  by prefix:", dict(kinds))
    print("  not SteamAPI_ISteam*:", [n for n in names if not n.startswith("SteamAPI_ISteam") and "Networking" not in n
                                      and "servernetadr" not in n and "gameserveritem" not in n])

    # 2. inside Steamworks.NET: method -> P/Invokes reached (transitively)
    sw_methods = {}
    direct = defaultdict(set)
    for idx, m in enumerate(t.MethodDef.rows, 1):
        key = f"{owner.get(idx, '?')}::{m.Name}"
        sw_methods[idx] = key
        for opname, table, rid in calls_in(pe, m):
            if table == 6:  # MethodDef
                direct[idx].add(rid)
    def reach(idx, seen):
        if idx in seen:
            return set()
        seen.add(idx)
        got = set()
        if idx in pinvoke:
            got.add(pinvoke[idx])
        for c in direct.get(idx, ()):
            got |= reach(c, seen)
        return got
    # a wrapper's own P/Invokes; the transitive set only for the few (InitEx, RunCallbacks) that call none itself
    by_name = defaultdict(set)
    for idx, key in sw_methods.items():
        own = {pinvoke[c] for c in direct.get(idx, ()) if c in pinvoke}
        by_name[key] |= own or (reach(idx, set()) if key.startswith("Steamworks.SteamAPI::") else set())

    # 3. game assemblies
    result = {"binding": {"entry_points": names, "modules": dict(modules)}, "assemblies": {}}
    used_flat = set()
    for fn in sorted(os.listdir(data)):
        if not fn.endswith(".dll") or fn == "Steamworks.NET.dll" or fn.startswith(("System.", "Microsoft.")):
            continue
        try:
            gpe, gt, gowner = load(os.path.join(data, fn))
        except Exception:
            continue
        if not gt or not gt.AssemblyRef or not any(str(a.Name) == "Steamworks.NET" for a in gt.AssemblyRef.rows):
            continue
        refs = {}
        for i, mr in enumerate(gt.MemberRef.rows, 1):
            asm, tn = memberref_parent(gt, mr)
            if asm == "Steamworks.NET":
                refs[i] = f"{tn}::{mr.Name}"
        # generic instantiations (Callback<T>, CallResult<T>): TypeSpec parents; MethodSpec -> MemberRef
        types = sorted({type_name(r) for r in gt.TypeRef.rows
                        if r.ResolutionScope and r.ResolutionScope.row is not None
                        and str(getattr(r.ResolutionScope.row, "Name", "")) == "Steamworks.NET"})
        mspec = {}
        if gt.MethodSpec:
            for i, ms in enumerate(gt.MethodSpec.rows, 1):
                if ms.Method.table.name == "MemberRef":
                    mspec[i] = ms.Method.row_index
        callers = defaultdict(set)
        for idx, m in enumerate(gt.MethodDef.rows, 1):
            who = f"{gowner.get(idx, '?')}::{m.Name}"
            for opname, table, rid in calls_in(gpe, m):
                if table == 0x2B:
                    rid, table = mspec.get(rid, 0), 0x0A
                if table == 0x0A and rid in refs:
                    callers[refs[rid]].add(who)
        api = {}
        for key in sorted(set(refs.values())):
            flat = sorted(by_name.get(key, set()))
            api[key] = {"flat": flat, "callers": sorted(callers.get(key, ()))}
            used_flat |= set(flat)
        result["assemblies"][fn] = {"api": api, "types": types}
        print(f"\n{fn}: {len(api)} Steamworks.NET members referenced, {len(types)} Steamworks types")
        for key, v in api.items():
            if key.split("::")[0].split(".")[-1].startswith(("Steam", "Callback", "CallResult", "CSteamID")) or v["flat"]:
                print(f"  {key}  -> {', '.join(v['flat'][:6])}{' ...' if len(v['flat']) > 6 else ''}")
                for c in v["callers"][:8]:
                    print(f"      from {c}")
        print("  types:", ", ".join(x.replace("Steamworks.", "") for x in types))
    result["flat_used"] = sorted(used_flat)
    print(f"\nflat functions reachable from the game's calls: {len(used_flat)}")
    if out_json:
        with open(out_json, "w") as f:
            json.dump(result, f, indent=1)


if __name__ == "__main__":
    main()
