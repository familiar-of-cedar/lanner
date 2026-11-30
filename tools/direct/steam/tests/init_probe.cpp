// steam-init-probe: loads a libsteam_api.so (the shim, or Valve's own) and calls SteamAPI_InitFlat once, the way
// a game starts Steam, prints the result and Valve's message, and, only if init succeeded, makes six READ-ONLY
// calls (logged on, app id, universe, subscribed, cloud enabled for the app, cloud file count) and shuts down.
// It writes nothing to Steam, sets no rich presence and reads no file. Used:
//  - in CI, against VALVE'S REAL LIBRARY behind the proxy with no Steam client: init must fail exactly as when
//    Valve's library is loaded directly (tests/real_library.sh);
//  - on the phone (lab), as a bionic process against the proxy in the container (docs/direct/steam-1.md).
//   steam-init-probe LIBSTEAM_API.so
// Exit status: the ESteamAPIInitResult (0 = OK), 100 if the library could not be loaded.
#include "steam/steam_api.h"
#include "steam/steam_api_flat.h"

#include <cstdio>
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

    // Interfaces as the game's Steamworks.NET gets them (FindOrCreateUserInterface with its SDK's version strings),
    // so the native engine's steam bridge, when it is the library, maps them as it does for the game.
    auto hsteamuser = sym<HSteamUser (*)()>(lib, "SteamAPI_GetHSteamUser");
    auto find = sym<void *(*)(HSteamUser, const char *)>(lib, "SteamInternal_FindOrCreateUserInterface");
    auto get = [&](const char *version) { return hsteamuser && find ? find(hsteamuser(), version) : nullptr; };
    auto logged_on = sym<bool (*)(ISteamUser *)>(lib, "SteamAPI_ISteamUser_BLoggedOn");
    auto app_id = sym<uint32 (*)(ISteamUtils *)>(lib, "SteamAPI_ISteamUtils_GetAppID");
    auto universe = sym<EUniverse (*)(ISteamUtils *)>(lib, "SteamAPI_ISteamUtils_GetConnectedUniverse");
    auto subscribed = sym<bool (*)(ISteamApps *)>(lib, "SteamAPI_ISteamApps_BIsSubscribed");
    auto cloud_app = sym<bool (*)(ISteamRemoteStorage *)>(lib, "SteamAPI_ISteamRemoteStorage_IsCloudEnabledForApp");
    auto file_count = sym<int32 (*)(ISteamRemoteStorage *)>(lib, "SteamAPI_ISteamRemoteStorage_GetFileCount");
    if (logged_on && app_id && universe && subscribed && cloud_app && file_count) {
        auto *u = static_cast<ISteamUser *>(get(STEAMUSER_INTERFACE_VERSION));
        auto *t = static_cast<ISteamUtils *>(get(STEAMUTILS_INTERFACE_VERSION));
        auto *a = static_cast<ISteamApps *>(get(STEAMAPPS_INTERFACE_VERSION));
        auto *s = static_cast<ISteamRemoteStorage *>(get(STEAMREMOTESTORAGE_INTERFACE_VERSION));
        printf("BLoggedOn %d; GetAppID %u; universe %d; BIsSubscribed %d; IsCloudEnabledForApp %d; cloud files %d\n",
               u ? logged_on(u) : -1, t ? app_id(t) : 0, t ? static_cast<int>(universe(t)) : -1,
               a ? subscribed(a) : -1, s ? cloud_app(s) : -1, s ? file_count(s) : -1);
    } else {
        printf("read-only calls: a function is missing from the library\n");
    }
    shutdown();
    return 0;
}
