// steam-init-probe: loads a libsteam_api.so (the shim, or Valve's own) and calls SteamAPI_InitFlat once, the way
// a game starts Steam, prints the result and Valve's message, and, only if init succeeded, makes six READ-ONLY
// calls (logged on, app id, universe, subscribed, cloud enabled for the app, cloud file count) and shuts down.
// It writes nothing to Steam, sets no rich presence and reads no file. Used:
//  - in CI, against VALVE'S REAL LIBRARY behind the proxy with no Steam client: init must fail exactly as when
//    Valve's library is loaded directly (tests/real_library.sh);
//  - in CI, against the test double, where it must fetch its interfaces the way Steamworks.NET does (tests/test_main.cpp);
//  - on the phone (lab), as a bionic process against the proxy in the container (docs/direct/steam-1.md).
//   steam-init-probe LIBSTEAM_API.so
// Interfaces are fetched as Steamworks.NET 2024.8.0's CSteamAPIContext.Init does (asmdump ifaces proves the list): the
// client through SteamInternal_CreateInterface("SteamClient021"), then SteamAPI_ISteamClient_GetISteam<Name>(client,
// user, pipe, "<Name>NNN") with the SDK 1.60 version strings. The native engine's steam bridge maps exactly those
// calls onto the interface versions Valve's library is built for; SteamInternal_FindOrCreateUserInterface it maps
// only for four families (Timeline, NetworkingMessages/Sockets/Utils), so fetching Utils or User through it, as lab 6's
// first probe did, hands back the client's old-version object and the flat call lands one vtable slot early
// (GetAppID read the battery level and printed 255).
// If SteamAppId is set, GetAppID must equal it. Exit status: the ESteamAPIInitResult (0 = OK), 100 if the library
// could not be loaded, 101 if an interface is NULL or GetAppID disagrees with SteamAppId.
#include "steam/steam_api.h"
#include "steam/steam_api_flat.h"

#include <cstdio>
#include <cstdlib>
#include <dlfcn.h>

template <typename F>
F sym(void *lib, const char *name)
{
    return reinterpret_cast<F>(dlsym(lib, name));
}

int main(int argc, char **argv)
{
    if (argc != 2) {
        fprintf(stderr, "usage: steam-init-probe LIBSTEAM_API.so\n");
        return 64;
    }
    void *lib = dlopen(argv[1], RTLD_NOW | RTLD_LOCAL);
    if (!lib) {
        fprintf(stderr, "steam-init-probe: %s\n", dlerror());
        return 100;
    }
    auto init = sym<ESteamAPIInitResult (*)(SteamErrMsg *)>(lib, "SteamAPI_InitFlat");
    auto shutdown = sym<void (*)()>(lib, "SteamAPI_Shutdown");
    if (!init || !shutdown) {
        fprintf(stderr, "steam-init-probe: SteamAPI_InitFlat or SteamAPI_Shutdown missing\n");
        return 100;
    }
    SteamErrMsg msg = {0};
    ESteamAPIInitResult r = init(&msg);
    printf("SteamAPI_InitFlat: %d \"%s\"\n", static_cast<int>(r), msg);
    fflush(stdout);
    if (r != k_ESteamAPIInitResult_OK)
        return static_cast<int>(r);

    auto client_create = sym<void *(*)(const char *)>(lib, "SteamInternal_CreateInterface");
    auto hsteamuser = sym<HSteamUser (*)()>(lib, "SteamAPI_GetHSteamUser");
    auto hsteampipe = sym<HSteamPipe (*)()>(lib, "SteamAPI_GetHSteamPipe");
    auto get_user = sym<void *(*)(void *, HSteamUser, HSteamPipe, const char *)>(lib, "SteamAPI_ISteamClient_GetISteamUser");
    auto get_utils = sym<void *(*)(void *, HSteamPipe, const char *)>(lib, "SteamAPI_ISteamClient_GetISteamUtils");
    auto get_apps = sym<void *(*)(void *, HSteamUser, HSteamPipe, const char *)>(lib, "SteamAPI_ISteamClient_GetISteamApps");
    auto get_storage =
        sym<void *(*)(void *, HSteamUser, HSteamPipe, const char *)>(lib, "SteamAPI_ISteamClient_GetISteamRemoteStorage");
    auto logged_on = sym<bool (*)(ISteamUser *)>(lib, "SteamAPI_ISteamUser_BLoggedOn");
    auto app_id = sym<uint32 (*)(ISteamUtils *)>(lib, "SteamAPI_ISteamUtils_GetAppID");
    auto universe = sym<EUniverse (*)(ISteamUtils *)>(lib, "SteamAPI_ISteamUtils_GetConnectedUniverse");
    auto subscribed = sym<bool (*)(ISteamApps *)>(lib, "SteamAPI_ISteamApps_BIsSubscribed");
    auto cloud_app = sym<bool (*)(ISteamRemoteStorage *)>(lib, "SteamAPI_ISteamRemoteStorage_IsCloudEnabledForApp");
    auto file_count = sym<int32 (*)(ISteamRemoteStorage *)>(lib, "SteamAPI_ISteamRemoteStorage_GetFileCount");
    if (client_create && hsteamuser && hsteampipe && get_user && get_utils && get_apps && get_storage && logged_on &&
        app_id && universe && subscribed && cloud_app && file_count) {
        void *client = client_create(STEAMCLIENT_INTERFACE_VERSION);
        HSteamUser user = hsteamuser();
        HSteamPipe pipe = hsteampipe();
        auto *u = static_cast<ISteamUser *>(client ? get_user(client, user, pipe, STEAMUSER_INTERFACE_VERSION) : nullptr);
        auto *t = static_cast<ISteamUtils *>(client ? get_utils(client, pipe, STEAMUTILS_INTERFACE_VERSION) : nullptr);
        auto *a = static_cast<ISteamApps *>(client ? get_apps(client, user, pipe, STEAMAPPS_INTERFACE_VERSION) : nullptr);
        auto *st = static_cast<ISteamRemoteStorage *>(
            client ? get_storage(client, user, pipe, STEAMREMOTESTORAGE_INTERFACE_VERSION) : nullptr);
        uint32 id = t ? app_id(t) : 0;
        printf("BLoggedOn %d; GetAppID %u; universe %d; BIsSubscribed %d; IsCloudEnabledForApp %d; cloud files %d\n",
               u ? logged_on(u) : -1, id, t ? static_cast<int>(universe(t)) : -1, a ? subscribed(a) : -1,
               st ? cloud_app(st) : -1, st ? file_count(st) : -1);
        int rc = 0;
        if (!client || !u || !t || !a || !st) {
            printf("an interface came back NULL (client %p user %p utils %p apps %p storage %p)\n", client,
                   static_cast<void *>(u), static_cast<void *>(t), static_cast<void *>(a), static_cast<void *>(st));
            rc = 101;
        }
        const char *expect = getenv("SteamAppId");
        if (expect && *expect && static_cast<uint32>(strtoul(expect, nullptr, 10)) != id) {
            printf("GetAppID %u is not SteamAppId %s: the flat call did not reach the interface it was written for\n", id,
                   expect);
            rc = 101;
        } else if (expect && *expect && t) {
            printf("GetAppID matches SteamAppId %s\n", expect);
        }
        if (rc) {
            shutdown();
            return rc;
        }
    } else {
        printf("read-only calls: a function is missing from the library\n");
    }
    shutdown();
    return 0;
}
