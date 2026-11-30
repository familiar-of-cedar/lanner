#!/usr/bin/env python3
"""Could the game's Steamworks.NET land a flat call on the wrong vtable slot? (docs/direct/steam-3.md, item 1)

  ifaces_check.py ROUTES.txt LIBRARY_SDK_DIR GAME_SDK_DIR BRIDGE.c PROXY.cpp [--selftest]

ROUTES.txt is `asmdump ifaces Steamworks.NET.dll`: for every interface CSteamAPIContext.Init fetches, the entry point
and the version string Steamworks.NET asks for. LIBRARY_SDK_DIR holds the SDK of the library the proxy loads (steam/steam_api.json
and isteamclient.h): the version each interface is built for. GAME_SDK_DIR is the SDK the game's binding was written
against (1.60). BRIDGE.c is the native engine's steam bridge, which stands in front of that library; PROXY.cpp is
the proxy, which creates the game's ISteamClient (op_create_interface) with the version the library's flat functions are laid out for.

Valve's flat functions call the interface through the vtable of the version the library was built for. The Steam client
serves the version it is asked for. So an interface fetched with an OLDER version string, left alone, is an object with an
older layout under the library's flat functions: the call lands on the wrong slot (lab 6: GetAppID read the battery
level). The bridge fixes this by serving the library's own version for each interface it maps. The same hazard exists one level up: the client object itself.
The game creates SteamClient021, the library's flat ISteamClient functions are laid out for SteamClient023, and the slots
of the GetISteam* methods after GetISteamScreenshots moved. Steam 3's fix, the library's own SteamClient(), was wrong: that
object is a SteamClient017 (lab 7 still logged three "Missing interface adapter" lines, and tests/client_layout.sh reads
the 017 from Valve's real library). This check models the layouts of 017, 021 and 023 (the test double's tables, themselves
checked against the two headers here), lists what every GetISteam* fetch runs on each, and requires the proxy to create
the version of the library's headers (build.sh's client_version.h, default in proxy_main.cpp) for any SteamClient0NN asked for. This check lists every
fetch the game's binding makes and says whether the bridge maps it; any fetch with a different version than the
library's that the bridge does not map is a FAIL. --selftest removes one mapping from the bridge in memory and demands
the check then fails (it has teeth).
"""
import json
import os
import re
import sys

# the slots the library's SteamClient() (a SteamClient017 object, read from the real library by client_layout.sh) has for the
# methods the flat GetISteam* functions call; the three pairs lab 7's proxy log showed are checked against this model below
LAB7_PAIRS = {"Music": "GetISteamUGC", "HTMLSurface": "GetISteamAppList", "Parties": "GetISteamVideo"}


def number(version):
    m = re.search(r"(\d+)$", version)
    return int(m.group(1)) if m else None


def load_bridge(path, drop=None):
    src = open(path).read()
    if drop:
        src = "\n".join(l for l in src.splitlines() if drop not in l)
    acc = {}
    for m in re.finditer(r"^ACCESSOR\((\w+), (\d+), (\w+)\)", src, re.M):
        acc[m.group(1)] = (int(m.group(2)), m.group(3))
    # the hand-written GetISteamUtils: (self, pipe, version), version_number(version) == 11 served by SteamAPI_SteamUtils_v011
    u = re.search(r"EXPORT void \*SteamAPI_ISteamClient_GetISteamUtils\(.*?version_number\(version\) == (\d+).*?(SteamAPI_SteamUtils_v\d+)", src, re.S)
    if u and (not drop or "GetISteamUtils" not in drop):
        acc["Utils"] = (int(u.group(1)), u.group(2))
    dropped = set(re.findall(r"EXPORT void \*SteamAPI_ISteamClient_GetISteam(\w+)\(void \*self, int32_t user, int32_t pipe, const char \*version\)\s*\{\s*static int told;\s*return dropped", src))
    users = {}
    for m in re.finditer(r'\{"(\w+)", (\d+), (\w+),\s*"(\w+)"\}', src):
        users[m.group(1)] = (int(m.group(2)), m.group(3))
    return acc, dropped, users


def client_slots(header_path):
    """vtable slot of each ISteamClient method, from the order of the virtual declarations."""
    slots = {}
    for line in open(header_path):
        m = re.search(r"\bvirtual\s+[^()]*?\b(\w+)\s*\(", line)
        if m:
            slots[m.group(1)] = len(slots)
    return slots


def mock_layouts(mock_src):
    """The method order of SteamClient017/021/023 as the test double's tables give it (tests/mock_core.cpp)."""
    src = open(mock_src).read()
    head = re.search(r"k_head\[\] = \{(.*?)\};", src, re.S).group(1)
    names = lambda block: re.findall(r'"(\w+)"', block)
    out = {}
    for v in ("017", "021", "023"):
        tail = re.search(r"k_tail%s\[\] = \{(.*?)\};" % v, src, re.S).group(1)
        out[v] = names(head) + names(tail)
    return out


def main():
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    selftest = "--selftest" in sys.argv
    routes_file, sdk, game_sdk, bridge, proxy_src = args
    here = os.path.dirname(os.path.abspath(__file__))
    proxy_text = open(proxy_src).read()
    slots_game = client_slots(os.path.join(game_sdk, "steam", "isteamclient.h"))
    slots_lib = client_slots(os.path.join(sdk, "steam", "isteamclient.h"))
    api = json.load(open(os.path.join(sdk, "steam", "steam_api.json")))
    lib = {i["classname"][len("ISteam"):]: i.get("version_string") for i in api["interfaces"] if i["classname"] != "ISteamClient"}
    hdr = open(os.path.join(sdk, "steam", "isteamclient.h")).read()
    client_lib = re.search(r'#define STEAMCLIENT_INTERFACE_VERSION\s+"(\w+)"', hdr).group(1)
    layouts = mock_layouts(os.path.join(here, "mock_core.cpp"))
    fails_model = 0

    # the test double's SteamClient021 and 023 tables are the headers' (017 is inferred, below)
    for v, path, label in (("021", game_sdk, "the game's"), ("023", sdk, "the library's")):
        want = sorted(client_slots(os.path.join(path, "steam", "isteamclient.h")).items(), key=lambda kv: kv[1])
        got = layouts[v]
        # the headers' lists have no head/tail split; compare the whole order, ignoring names the public header omits
        if [n for n, _ in want] != got:
            print(f"FAIL the test double's SteamClient{v} method order differs from {label} isteamclient.h")
            print("  header:", [n for n, _ in want])
            print("  double:", got)
            fails_model += 1
    # the 017 model reproduces the three pairs lab 7's proxy log showed (a flat call through slot S of a 017 object)
    flat023 = {n: i for i, n in enumerate(layouts["023"])}
    for name, landed in LAB7_PAIRS.items():
        slot = flat023["GetISteam" + name]
        if layouts["017"][slot] != landed:
            print(f"FAIL the SteamClient017 model does not reproduce lab 7's 'Missing interface adapter ... {name}' line:"
                  f" slot {slot} is {layouts['017'][slot]}, not {landed}")
            fails_model += 1

    def run(drop=None, proxy_has_client_fix=True):
        acc, dropped, users = load_bridge(bridge, drop)
        rows, fails = [], fails_model
        m = re.search(r'#ifndef LANNER_LIB_CLIENT_VERSION\s+#define LANNER_LIB_CLIENT_VERSION\s+"(\w+)"', proxy_text)
        client_fix = (proxy_has_client_fix and "create_fn(lib_version)" in proxy_text and m is not None and m.group(1) == client_lib)
        for line in open(routes_file):
            parts = line.split()
            if len(parts) < 4 or parts[0] != "ROUTE" or parts[-1] != "Steamworks.CSteamAPIContext.Init":
                continue
            entry, version = parts[1], parts[2]
            if entry == "SteamInternal_CreateInterface":
                ok = version == client_lib or client_fix
                rows.append(("SteamClient", version, client_lib, "CreateInterface",
                             ("ok, the proxy creates %s for the game, the version the library's flat functions are laid out for" % client_lib)
                             if client_fix else
                             "FAIL the library's flat functions need %s and the proxy does not create it (SteamClient() is a SteamClient017 object)" % client_lib,
                             "creates %s (any SteamClient0NN asked for)" % client_lib))
                fails += 0 if ok else 1
                continue
            if entry == "SteamInternal_FindOrCreateGameServerInterface":
                continue  # the game-server fallback for NetworkingUtils: the game runs no game server
            if entry.startswith("SteamAPI_ISteamClient_GetISteam"):
                name = entry[len("SteamAPI_ISteamClient_GetISteam"):]
                via = "GetISteam" + name
                mapped = acc.get(name)
                is_dropped = name in dropped
                have = lib.get(name)
            elif entry == "SteamInternal_FindOrCreateUserInterface":
                prefix = re.sub(r"\d+$", "", version)
                name = next((k for k in lib if lib[k] and re.sub(r"\d+$", "", lib[k]) == prefix), prefix)
                via = "FindOrCreateUserInterface"
                mapped = users.get(prefix)
                is_dropped = False
                have = lib.get(name)
            else:
                continue
            method = "GetISteam" + name
            via_client = entry.startswith("SteamAPI_ISteamClient_")
            slot = flat023.get(method)
            # what the flat call runs when the object is a 017 (the library's SteamClient(), lab 7) or a 021 (the game's, lab 6)
            on017 = layouts["017"][slot] if via_client and slot is not None and slot < len(layouts["017"]) else None
            on021 = layouts["021"][slot] if via_client and slot is not None and slot < len(layouts["021"]) else None
            note = ""
            if via_client and slot is not None and not client_fix:
                note = f" [FAIL a SteamClient0NN that is not {client_lib}: the flat call through slot {slot} runs {on017} (017) or {on021} (021)]"
                if on017 != method or on021 != method:
                    fails += 1
            if is_dropped and have is None:
                verdict = "ok, no such interface in the library: the bridge hands out a placeholder (no flat function exists to call)"
                resolves = "GetISteamGenericInterface (slot 12 of every client) if the client serves it, else a placeholder pointer"
            elif have is None:
                verdict = "FAIL no such interface in the library and the bridge has no placeholder"
                resolves = "-"
                fails += 1
            elif mapped:
                if mapped[0] != number(have):
                    verdict = f"FAIL the bridge serves v{mapped[0]} but the library is built for {have}"
                    resolves = "-"
                    fails += 1
                elif number(version) == number(have):
                    verdict = "ok, same version (the bridge passes it on)"
                    resolves = (f"the client's own object via {method}, slot {slot} of the {client_lib} client" if via_client
                                else "the library's FindOrCreateUserInterface (GetISteamGenericInterface, slot 12)")
                else:
                    verdict = f"ok, the bridge serves {mapped[1]} instead"
                    resolves = f"{mapped[1]} (the library's accessor for {have}); the client is not asked"
            elif number(version) == number(have):
                verdict = "ok, same version, not mapped (nothing to fix)"
                resolves = (f"the client's own object via {method}, slot {slot} of the {client_lib} client" if via_client
                            else "the library's FindOrCreateUserInterface (GetISteamGenericInterface, slot 12)")
            else:
                verdict = f"FAIL WRONG SLOT: asks for {version}, the library is built for {have}, and the bridge does not map it"
                resolves = "-"
                fails += 1
            if via_client and slot is not None and (on017 != method or on021 != method):
                note += f" [on a 017 object this call runs {on017}, on a 021 object {on021}]" if client_fix else ""
            rows.append((name, version, have or "-", via, verdict + note, resolves))
        return rows, fails

    rows, fails = run()
    if not rows:
        print("FAIL no interface fetches found in", routes_file)
        return 1
    w = [max(len(r[i]) for r in rows) for i in range(4)]
    print(f"{'interface':<{w[0]}}  {'game asks for':<{w[1]}}  {'library built for':<{w[2]}}  {'fetched through':<{w[3]}}  verdict")
    for r in rows:
        print(f"{r[0]:<{w[0]}}  {r[1]:<{w[1]}}  {r[2]:<{w[2]}}  {r[3]:<{w[3]}}  {r[4]}")
    print()
    print("what each fetch resolves to (after the fix):")
    for i, r in enumerate(rows, 1):
        print(f"{i:>2}. {r[0]} {r[1]}: {r[5]}")
    differ = sum(1 for r in rows if r[4].startswith("ok, the bridge serves"))
    wrong017 = sum(1 for r in rows if "[on a 017 object this call runs" in r[4])
    print(f"{len(rows)} interface fetches in CSteamAPIContext.Init; {differ} ask for a version the library is not built for and are all mapped; "
          f"{wrong017} would run another ISteamClient method on the library's own SteamClient() (a 017 object) or the game's 021 "
          f"(the proxy creates {client_lib} instead); {fails} wrong-slot hazards")
    if fails:
        return 1
    if selftest:
        for drop in ("ACCESSOR(Friends,", "EXPORT void *SteamAPI_ISteamClient_GetISteamUtils(", "{\"SteamNetworkingSockets\""):
            _, f = run(drop)
            if not f:
                print(f"FAIL selftest: removing the bridge's mapping for '{drop}' was not noticed")
                return 1
        _, f = run(None, proxy_has_client_fix=False)
        if not f:
            print("FAIL selftest: a proxy that does not create the library's client version was not noticed")
            return 1
        print("ok   selftest: removing the bridge's mapping of Friends, of Utils or of NetworkingSockets, or the proxy's client version, each makes this check fail")
    return 0


if __name__ == "__main__":
    sys.exit(main())
