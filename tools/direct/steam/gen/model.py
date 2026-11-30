"""steam_api.json -> one record per flat function, with every parameter classified for the wire."""
import hashlib
import json
import re

import annotations as ann

INT_TYPES = {"int", "int32", "uint32", "unsigned int", "uint16", "int16", "uint64", "int64", "size_t", "uint8",
             "uint32_t", "int32_t", "unsigned short"}
BUFFER_BASES = {"void", "char", "uint8", "unsigned char"}
# Structs that cannot be copied as bytes: they hold pointers or are only forward-declared in the SDK.
OPAQUE_STRUCTS = {"SteamDatagramRelayAuthTicket": "only forward-declared in the SDK",
                  "SteamDatagramHostedAddress": "only forward-declared in the SDK",
                  "SteamDatagramGameCoordinatorServerLogin": "only forward-declared in the SDK",
                  "SteamNetworkingMessage_t": "holds data and release-function pointers",
                  "MatchMakingKeyValuePair_t **": "array of pointers to filters"}

# Exported functions that are not in the json's interfaces (steam_api.h, steam_api_internal.h, steam_gameserver.h).
# (name, return type, [(type, name, attrs)]).
EXTRA = [
    ("SteamAPI_RestartAppIfNecessary", "bool", [("uint32", "unOwnAppID")]),
    ("SteamAPI_IsSteamRunning", "bool", []),
    ("SteamAPI_GetHSteamPipe", "HSteamPipe", []),
    ("SteamAPI_GetHSteamUser", "HSteamUser", []),
    ("SteamGameServer_GetHSteamPipe", "HSteamPipe", []),
    ("SteamGameServer_GetHSteamUser", "HSteamUser", []),
    ("SteamGameServer_BSecure", "bool", []),
    ("SteamGameServer_GetSteamID", "uint64", []),
    ("SteamGameServer_Shutdown", "void", []),
    ("SteamAPI_GetSteamInstallPath", "const char *", []),
    ("SteamAPI_SetBreakpadAppID", "void", [("uint32", "unAppID")]),
    ("SteamAPI_SetMiniDumpComment", "void", [("const char *", "pchMsg")]),
    ("SteamAPI_ReleaseCurrentThreadMemory", "void", []),
    ("SteamAPI_SetTryCatchCallbacks", "void", [("bool", "bTryCatchCallbacks")]),
    # the header's inline SteamClient() is C++; the library also exports a C symbol of that name
    ("SteamClient", "ISteamClient *", [], {"ret": "handle", "alias": True}),
    ("SteamInternal_CreateInterface", "void *", [("const char *", "ver")], {"ret": "handle"}),
    ("SteamInternal_FindOrCreateUserInterface", "void *", [("HSteamUser", "hSteamUser"), ("const char *", "pszVersion")],
     {"ret": "handle"}),
    ("SteamInternal_FindOrCreateGameServerInterface", "void *",
     [("HSteamUser", "hSteamUser"), ("const char *", "pszVersion")], {"ret": "handle"}),
    ("SteamInternal_GameServer_Init_V2", "ESteamAPIInitResult",
     [("uint32", "unIP"), ("uint16", "usGamePort"), ("uint16", "usQueryPort"), ("EServerMode", "eServerMode"),
      ("const char *", "pchVersionString"), ("const char *", "pszInternalCheckInterfaceVersions", "strlist"),
      ("SteamErrMsg *", "pOutErrMsg", "out")]),
]
# Written by hand in src/shim_core.cpp and src/proxy_main.cpp: init, shutdown, callback pump and dispatch.
CORE = ["SteamAPI_InitSafe", "SteamAPI_InitFlat", "SteamAPI_InitAnonymousUser", "SteamInternal_SteamAPI_Init",
        "SteamAPI_Shutdown", "SteamAPI_RunCallbacks", "SteamGameServer_RunCallbacks", "SteamAPI_ManualDispatch_Init",
        "SteamAPI_ManualDispatch_RunFrame", "SteamAPI_ManualDispatch_GetNextCallback",
        "SteamAPI_ManualDispatch_FreeLastCallback", "SteamAPI_ManualDispatch_GetAPICallResult",
        "SteamAPI_RegisterCallback", "SteamAPI_UnregisterCallback", "SteamAPI_RegisterCallResult",
        "SteamAPI_UnregisterCallResult", "SteamInternal_ContextInit"]
# Exported and answered locally with a log line: they act on the calling process, which is not where Steam's
# library lives.
LOCAL_ONLY = {"SteamAPI_UseBreakpadCrashHandler": "crash handler callbacks belong to the game process",
              "SteamAPI_WriteMiniDump": "a minidump of the game process cannot be written by the proxy"}

COUNT_NAME = re.compile(r"^(c|n|un|cb|cub|cch|i|u)?(Max|Num|Count)|(Count|Max|Size|Length|Len|Entries)$|^c[A-Z]|^cub|^cb|^cch|^n[A-Z].*s$|^unNum")


class Param:
    def __init__(self, ctype, name):
        self.ctype, self.name = ctype, name
        self.kind = "val"
        self.count = None      # C expression for the element count
        self.count_param = None
        self.why = ""

    @property
    def base(self):
        return re.sub(r"\bconst\b|[*&]", "", self.ctype).strip()

    @property
    def is_const(self):
        return self.ctype.strip().startswith("const ")


class Func:
    def __init__(self, name, ret):
        self.name, self.ret = name, ret
        self.params = []
        self.ret_kind = "val"
        self.status = "generated"   # generated | special | core | local | unsupported
        self.reason = ""
        self.iface = ""
        self.callresult = None
        self.oneway = False
        self.alias = False
        self.local_ret = None   # generated local answer: the C++ value the shim returns, "" for void; None: not generated (hand-written)
        self.trailing = []      # SDK skew: arguments only the proxy's library takes, passed by the proxy

    def wire_sig(self):
        extra = "".join(f"+{t} {n}={v}" for t, n, v, _ in self.trailing)
        return self.name + "(" + ",".join(f"{p.kind}:{p.ctype}:{p.count or ''}" for p in self.params) + ")" + \
            f"->{self.ret_kind}:{self.ret}:{self.status}{extra}"


def load(path):
    with open(path) as f:
        return json.load(f)


def build(api):
    funcptr = {t["typedef"] for t in api["typedefs"] if "(" in t["type"]}
    ifaces = {i["classname"] for i in api["interfaces"]}
    ptr_structs = {s["struct"] for s in api["structs"] + api["callback_structs"]
                   if any("*" in f["fieldtype"] or "(" in f["fieldtype"] for f in s["fields"])}
    funcs = []

    def classify(fn, f, raw_params, self_kind):
        errors = []
        for i, rp in enumerate(raw_params):
            err = classify_one(fn, f, raw_params, self_kind, i, rp)
            if err:
                errors.append(err)
        return errors[0] if errors else None

    def classify_one(fn, f, raw_params, self_kind, i, rp):
        if True:
            p = Param(rp.get("paramtype_flat", rp["paramtype"]), rp["paramname"])
            f.params.append(p)
            t = p.ctype
            depth = t.count("*") + t.count("&")
            key = (fn, p.name)
            if i == 0 and self_kind:
                p.kind = self_kind
                return None
            if rp.get("attr") == "strlist":
                p.kind = "strlist"
                return None
            if depth == 0:
                if p.base in funcptr:
                    return f"function pointer parameter {p.name}"
                return None
            if depth > 1:
                return f"{t.strip()} {p.name}: pointer to pointer"
            base = p.base
            if base in ifaces or base.startswith("ISteam"):
                return f"{p.name} is a game-implemented {base} object"
            if base in OPAQUE_STRUCTS:
                return f"{base}: {OPAQUE_STRUCTS[base]}"
            if t.strip() == "const char *" and key not in ann.COUNT:
                p.kind = "str"
                return None
            if base == "SteamParamStringArray_t":
                p.kind = "strarray"
                return None
            if base == "SteamNetworkingConfigValue_t" and i > 0 and raw_params[i - 1]["paramname"] == "nOptions":
                p.kind, p.count, p.count_param = "cfgvals", "nOptions", "nOptions"
                return None
            if base in ptr_structs:
                return f"{base} holds pointers"
            is_ref = "&" in t
            # count: annotation table, then the json, then the rule
            count, src = None, ""
            if key in ann.COUNT:
                count, src = ann.COUNT[key], "table"
            elif not is_ref:
                for k in ("array_count", "buffer_count", "out_array_count", "out_string_count", "out_buffer_count"):
                    if rp.get(k):
                        count, src = rp[k], "json"
                        break
                if rp.get("out_array_call"):
                    count, src = rp["out_array_call"].split(",")[0], "json"
                if count is None and i + 1 < len(raw_params):
                    nxt = raw_params[i + 1]
                    ntype = nxt["paramtype"].strip()
                    if base in BUFFER_BASES and ntype in INT_TYPES:
                        count, src = nxt["paramname"], "rule: buffer then size"
                    elif base in BUFFER_BASES and ntype.rstrip(" *") in INT_TYPES and ntype.endswith("*") \
                            and not p.is_const:
                        count, src = nxt["paramname"], "rule: buffer then pointer to size"
                    elif base not in BUFFER_BASES and ntype in INT_TYPES and COUNT_NAME.search(nxt["paramname"]):
                        count, src = nxt["paramname"], "rule: array then count"
            if count is None and base in BUFFER_BASES:
                return f"{t.strip()} {p.name}: buffer with no length parameter"
            p.why = src
            names = [x["paramname"] for x in raw_params]
            if count is not None:
                p.count = count
                m = re.match(r"^[A-Za-z_]\w*", count)
                if m and m.group(0) in names:
                    p.count_param = m.group(0)
            if key in ann.DIRECTION:
                direction = ann.DIRECTION[key]
            elif p.is_const:
                direction = "in"
            elif any(k in rp for k in ("out_array_count", "out_string_count", "out_buffer_count", "out_struct",
                                       "out_array_call")) and "array_count" not in rp:
                direction = "out"
            else:
                direction = "inout"
            if is_ref:
                p.kind = "ref_in" if direction == "in" else "ref_inout"
            elif count is not None:
                p.kind = "arr_" + direction
            else:
                p.kind = "pod_" + direction
        return None

    def ret_kind(f, forced=None):
        r = f.ret.strip()
        if forced:
            return forced
        if r == "void":
            return "void"
        if r == "const char *":
            return "str"
        if r.endswith("*"):
            b = r.rstrip(" *").replace("const ", "")
            if b in ifaces:
                return "handle"
            if b == "void":
                return None
            if b in OPAQUE_STRUCTS or b in ptr_structs:
                return None
            return "podptr"
        return "val"

    def finish(f, err):
        if f.name in ann.LOCAL_ANSWERS:
            ret_expr, f.reason = ann.LOCAL_ANSWERS[f.name]
            f.local_ret = ret_expr or ""   # "" = void
            f.status = "local"
            funcs.append(f)
            return
        f.trailing = list(ann.TRAILING_ARGS.get(f.name, []))
        if f.name in ann.SPECIAL:
            f.status, f.reason = "special", ann.SPECIAL[f.name]
        elif f.name in ann.UNSUPPORTED:
            f.status, f.reason = "unsupported", ann.UNSUPPORTED[f.name]
        elif err:
            f.status, f.reason = "unsupported", err
        elif f.ret_kind is None:
            f.status, f.reason = "unsupported", f"returns {f.ret.strip()}"
        f.oneway = (f.status == "generated" and f.ret_kind == "void"
                    and all(p.kind in ("val", "self_iface", "str", "pod_in", "arr_in", "ref_in", "strarray", "cfgvals")
                            for p in f.params))
        funcs.append(f)

    for it in api["interfaces"]:
        cls = it["classname"]
        for acc in it.get("accessors", []):
            f = Func(acc["name_flat"], cls + " *")
            f.iface, f.ret_kind = cls, "handle"
            finish(f, None)
        for m in it["methods"]:
            f = Func(m["methodname_flat"], m.get("returntype_flat", m["returntype"]))
            f.iface, f.callresult = cls, m.get("callresult")
            raw = [{"paramname": "self", "paramtype": cls + " *"}] + m["params"]
            if cls in ann.GAME_OBJECT_INTERFACES:
                err = f"{cls} is an object the game implements; this calls into the game, not into Steam"
                for rp in raw:
                    f.params.append(Param(rp.get("paramtype_flat", rp["paramtype"]), rp["paramname"]))
            else:
                err = classify(f.name, f, raw, "self_iface")
            f.ret_kind = ret_kind(f, "handle" if (cls == "ISteamClient" and f.ret.strip() == "void *") else None)
            finish(f, err)
    for st in api["structs"]:
        for m in st.get("methods", []):
            f = Func(m["methodname_flat"], m.get("returntype_flat", m["returntype"]))
            f.iface = st["struct"]
            raw = [{"paramname": "self", "paramtype": st["struct"] + " *"}] + m["params"]
            if st["struct"] in OPAQUE_STRUCTS and f.name not in ann.SPECIAL:
                err = f"{st['struct']}: {OPAQUE_STRUCTS[st['struct']]}"
                for rp in raw:
                    f.params.append(Param(rp.get("paramtype_flat", rp["paramtype"]), rp["paramname"]))
            elif st["struct"] in ptr_structs and f.name not in ann.SPECIAL:
                err = f"{st['struct']} holds pointers"
                for rp in raw:
                    f.params.append(Param(rp.get("paramtype_flat", rp["paramtype"]), rp["paramname"]))
            else:
                err = classify(f.name, f, raw, "self_struct")
            f.ret_kind = ret_kind(f)
            finish(f, err)
    for e in EXTRA:
        name, ret, params = e[0], e[1], e[2]
        opts = e[3] if len(e) > 3 else {}
        f = Func(name, ret)
        f.iface = "(library)"
        f.alias = bool(opts.get("alias"))
        raw = []
        for p in params:
            rp = {"paramtype": p[0], "paramname": p[1]}
            if len(p) > 2 and p[2] == "strlist":
                rp["attr"] = "strlist"
            if len(p) > 2 and p[2] == "out":
                rp["out_struct"] = ""
            raw.append(rp)
        err = classify(name, f, raw, None)
        f.ret_kind = ret_kind(f, opts.get("ret"))
        finish(f, err)
    for name in CORE:
        f = Func(name, "")
        f.iface, f.status, f.reason = "(library)", "core", "init, shutdown and callback delivery: src/shim_core.cpp"
        funcs.append(f)
    for name, why in LOCAL_ONLY.items():
        f = Func(name, "")
        f.iface, f.status, f.reason = "(library)", "local", why
        funcs.append(f)
    funcs.sort(key=lambda f: f.name)
    for i, f in enumerate(funcs):
        f.mid = i
    return funcs


def protocol_hash(funcs, version):
    h = hashlib.sha256(f"lanner-steam-wire-{version}\n".encode())
    for f in funcs:
        h.update(f.wire_sig().encode() + b"\n")
    return int.from_bytes(h.digest()[:8], "little")
