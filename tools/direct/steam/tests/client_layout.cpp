// steam-client-layout: reads which vtable slot each flat SteamAPI_ISteamClient_GetISteam* function of a libsteam_api.so calls
// through. The functions are thunks (the interface pointer is the only thing they use), so a fake client whose slot N
// returns N shows the slot without any Steam client. Run against Valve's REAL library in CI (tests/client_layout.sh).
//   steam-client-layout LIBSTEAM_API.so      prints "GetISteamUser 5" per function, "GetISteamGameSearch absent" if missing
#include <cstdio>
#include <dlfcn.h>
#include <utility>

namespace {
constexpr int kSlots = 64;
void *g_vtable[kSlots];
void *g_object = g_vtable;

template <int N>
void *slot_fn(void *, long, long, const char *)
{
    return reinterpret_cast<void *>(static_cast<long>(1000 + N));
}
template <int... N>
void fill(std::integer_sequence<int, N...>)
{
    ((g_vtable[N] = reinterpret_cast<void *>(&slot_fn<N>)), ...);
}
}  // namespace

int main(int argc, char **argv)
{
    if (argc != 2) {
        fprintf(stderr, "usage: steam-client-layout LIBSTEAM_API.so\n");
        return 64;
    }
    void *lib = dlopen(argv[1], RTLD_NOW | RTLD_LOCAL);
    if (!lib) {
        fprintf(stderr, "steam-client-layout: %s\n", dlerror());
        return 100;
    }
    fill(std::make_integer_sequence<int, kSlots>());
    static const char *const names[] = {"User", "GameServer", "Friends", "Utils", "Matchmaking", "MatchmakingServers",
                                        "GenericInterface", "UserStats", "GameServerStats", "Apps", "Networking",
                                        "RemoteStorage", "Screenshots", "GameSearch", "HTTP", "Controller", "UGC", "Music",
                                        "MusicRemote", "HTMLSurface", "Inventory", "Video", "ParentalSettings", "Input",
                                        "Parties", "RemotePlay"};
    for (const char *n : names) {
        char sym[96];
        snprintf(sym, sizeof sym, "SteamAPI_ISteamClient_GetISteam%s", n);
        void *f = dlsym(lib, sym);
        if (!f) {
            printf("GetISteam%s absent\n", n);
            continue;
        }
        void *r = reinterpret_cast<void *(*)(void *, long, long, const char *)>(f)(&g_object, 1, 1, "x");
        printf("GetISteam%s %ld\n", n, reinterpret_cast<long>(r) - 1000);
    }
    return 0;
}
