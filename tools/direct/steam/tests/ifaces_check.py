#!/usr/bin/env python3
"""Could the game's Steamworks.NET land a flat call on the wrong vtable slot? (docs/direct/steam-3.md, item 1)

  ifaces_check.py ROUTES.txt LIBRARY_SDK_DIR GAME_SDK_DIR BRIDGE.c PROXY.cpp [--selftest]

ROUTES.txt is `asmdump ifaces Steamworks.NET.dll`: for every interface CSteamAPIContext.Init fetches, the entry point
and the version string Steamworks.NET asks for. LIBRARY_SDK_DIR holds the SDK of the library the proxy loads (steam/steam_api.json
and isteamclient.h): the version each interface is built for. GAME_SDK_DIR is the SDK the game's binding was written
against (1.60). BRIDGE.c is the native engine's steam bridge, which stands in front of that library; PROXY.cpp is
the proxy, which hands the game the library's own ISteamClient (op_create_interface).

Valve's flat functions call the interface through the vtable of the version the library was built for. The Steam client
serves the version it is asked for. So an interface fetched with an OLDER version string, left alone, is an object with an
older layout under the library's flat functions: the call lands on the wrong slot (lab 6: GetAppID read the battery
level). The bridge fixes this by serving the library's own version for each interface it maps. The same hazard exists one level up: the client object itself.
The game creates SteamClient021, the library's flat ISteamClient functions are laid out for SteamClient023, and the slots
of the GetISteam* methods after GetISteamScreenshots moved. This check computes the slot of every GetISteam* method in
both headers and requires the proxy to serve the library's own client wherever they differ. This check lists every
fetch the game's binding makes and says whether the bridge maps it; any fetch with a different version than the
library's that the bridge does not map is a FAIL. --selftest removes one mapping from the bridge in memory and demands
the check then fails (it has teeth).
"""
import json
import os
import re
import sys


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


def main():
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    selftest = "--selftest" in sys.argv
    routes_file, sdk, game_sdk, bridge, proxy_src = args
    proxy_text = open(proxy_src).read()
    slots_game = client_slots(os.path.join(game_sdk, "steam", "isteamclient.h"))
    slots_lib = client_slots(os.path.join(sdk, "steam", "isteamclient.h"))
    api = json.load(open(os.path.join(sdk, "steam", "steam_api.json")))
    lib = {i["classname"][len("ISteam"):]: i.get("version_string") for i in api["interfaces"] if i["classname"] != "ISteamClient"}
    hdr = open(os.path.join(sdk, "steam", "isteamclient.h")).read()
    client_lib = re.search(r'#define STEAMCLIENT_INTERFACE_VERSION\s+"(\w+)"', hdr).group(1)

    def run(drop=None, proxy_has_client_fix=True):
        acc, dropped, users = load_bridge(bridge, drop)
        rows, fails = [], 0
        client_fix = proxy_has_client_fix and "void op_create_interface(" in proxy_text and "SteamClient()" in proxy_text
        for line in open(routes_file):
            parts = line.split()
            if len(parts) < 4 or parts[0] != "ROUTE" or parts[-1] != "Steamworks.CSteamAPIContext.Init":
                continue
            entry, version = parts[1], parts[2]
            if entry == "SteamInternal_CreateInterface":
                ok = version == client_lib or client_fix
                rows.append(("SteamClient", version, client_lib, "CreateInterface",
                             "ok, same version" if version == client_lib else
                             "ok, the proxy serves the library's own SteamClient()" if client_fix else
                             "FAIL the library's client is another version and the proxy does not serve its own"))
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
            shifted = entry.startswith("SteamAPI_ISteamClient_") and method in slots_game and slots_game.get(method) != slots_lib.get(method)
            note = ""
            if shifted:
                if client_fix:
                    note = f" [client slot {slots_game[method]} in SteamClient021, {slots_lib.get(method, 'gone')} in the library's: served the library's own client]"
                else:
                    note = f" [FAIL client slot {slots_game[method]} in SteamClient021 but {slots_lib.get(method, 'gone')} in the library's: the flat call runs another ISteamClient method]"
                    fails += 1
            if is_dropped and have is None:
                verdict = "ok, no such interface in the library: the bridge hands out a placeholder (no flat function exists to call)"
            elif have is None:
                verdict = "FAIL no such interface in the library and the bridge has no placeholder"
                fails += 1
            elif mapped:
                if mapped[0] != number(have):
                    verdict = f"FAIL the bridge serves v{mapped[0]} but the library is built for {have}"
                    fails += 1
                elif number(version) == number(have):
                    verdict = "ok, same version (the bridge passes it on)"
                else:
                    verdict = f"ok, the bridge serves {mapped[1]} instead"
            elif number(version) == number(have):
                verdict = "ok, same version, not mapped (nothing to fix)"
            else:
                verdict = f"FAIL WRONG SLOT: asks for {version}, the library is built for {have}, and the bridge does not map it"
                fails += 1
            rows.append((name, version, have or "-", via, verdict + note))
        return rows, fails

    rows, fails = run()
    if not rows:
        print("FAIL no interface fetches found in", routes_file)
        return 1
    w = [max(len(r[i]) for r in rows) for i in range(4)]
    print(f"{'interface':<{w[0]}}  {'game asks for':<{w[1]}}  {'library built for':<{w[2]}}  {'fetched through':<{w[3]}}  verdict")
    for r in rows:
        print(f"{r[0]:<{w[0]}}  {r[1]:<{w[1]}}  {r[2]:<{w[2]}}  {r[3]:<{w[3]}}  {r[4]}")
    differ = sum(1 for r in rows if r[4].startswith("ok, the bridge serves"))
    shifted = sum(1 for r in rows if "[client slot" in r[4])
    print(f"{len(rows)} interface fetches in CSteamAPIContext.Init; {differ} ask for a version the library is not built for and are all mapped; "
          f"{shifted} would run another ISteamClient method on a SteamClient021 object (served the library's client instead); {fails} wrong-slot hazards")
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
            print("FAIL selftest: a proxy that hands out the game's SteamClient021 was not noticed")
            return 1
        print("ok   selftest: removing the bridge's mapping of Friends, of Utils or of NetworkingSockets, or the proxy's own-client fix, each makes this check fail")
    return 0


if __name__ == "__main__":
    sys.exit(main())
