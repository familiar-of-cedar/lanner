// TEST DOUBLE of the Steam client's steamclient.so, for tests/client_layout.sh only: it answers CreateInterface with an
// object whose every method returns 0 and writes each version string it is asked for to $FAKE_CLIENT_LOG. Valve's library
// loads it from the path it expects steamclient.so at, creates its ISteamClient objects, gets no pipe and fails the init:
// that is enough to read which SteamClient versions SteamAPI_Init asks for. Never built into the app.
#include <cstdio>
#include <cstdlib>

namespace {
long nothing() { return 0; }
void *g_vtable[128];
void *g_object = g_vtable;
}  // namespace

extern "C" __attribute__((visibility("default"))) void *CreateInterface(const char *version, int *return_code)
{
    if (const char *log = getenv("FAKE_CLIENT_LOG")) {
        if (FILE *f = fopen(log, "a")) {
            fprintf(f, "%s\n", version ? version : "(null)");
            fclose(f);
        }
    }
    if (return_code)
        *return_code = 0;
    for (auto &slot : g_vtable)
        slot = reinterpret_cast<void *>(&nothing);
    return &g_object;
}
