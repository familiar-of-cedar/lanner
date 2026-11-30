/* Minimal CoreCLR-hosting-API host, the same calls Godot's Android export makes on libmonosgen:
   host RUNTIME_LIB APP_DIR FRAMEWORK_DIR APP.dll  (TPA = every dll in both folders by full path, so Mono maps each
   assembly from its file and finds <assembly>.dll.so beside it). */
#include <dlfcn.h>
#include <dirent.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

typedef int (*init_fn)(const char*, const char*, int, const char**, const char**, void**, unsigned int*);
typedef int (*exec_fn)(void*, unsigned int, int, const char**, const char*, unsigned int*);

static void add(char **tpa, size_t *cap, const char *dir)
{
    DIR *d = opendir(dir); struct dirent *e;
    while (d && (e = readdir(d))) {
        size_t n = strlen(e->d_name);
        if (n > 4 && !strcmp(e->d_name + n - 4, ".dll")) {
            size_t need = strlen(*tpa) + strlen(dir) + n + 3;
            if (need > *cap) { *cap = need * 2; *tpa = realloc(*tpa, *cap); }
            strcat(*tpa, dir); strcat(*tpa, "/"); strcat(*tpa, e->d_name); strcat(*tpa, ":");
        }
    }
    if (d) closedir(d);
}

int main(int argc, char **argv)
{
    if (argc < 5) { fprintf(stderr, "usage: host RUNTIME_LIB APP_DIR FRAMEWORK_DIR APP.dll\n"); return 2; }
    void *lib = dlopen(argv[1], RTLD_NOW | RTLD_GLOBAL);
    if (!lib) { fprintf(stderr, "dlopen: %s\n", dlerror()); return 3; }
    init_fn init = (init_fn)dlsym(lib, "coreclr_initialize");
    exec_fn exec = (exec_fn)dlsym(lib, "coreclr_execute_assembly");
    /* HOST_AOT_MODE=<MonoAotMode number> (1 normal, 2 hybrid, 3 full, 5 full+interp): what D1's host sets from
       DROIDDECK_DIRECT_MONO_AOT_MODE; it has to happen before the first runtime call. */
    if (getenv("HOST_AOT_MODE")) {
        void (*set_mode)(int) = (void (*)(int))dlsym(lib, "mono_jit_set_aot_mode");
        if (set_mode) set_mode(atoi(getenv("HOST_AOT_MODE")));
    }
    size_t cap = 1 << 16; char *tpa = calloc(1, cap);
    add(&tpa, &cap, argv[2]); add(&tpa, &cap, argv[3]);
    char app[4096]; snprintf(app, sizeof app, "%s/%s", argv[2], argv[4]);
    const char *keys[] = { "TRUSTED_PLATFORM_ASSEMBLIES", "NATIVE_DLL_SEARCH_DIRECTORIES", "APP_CONTEXT_BASE_DIRECTORY" };
    const char *vals[] = { tpa, argv[3], argv[2] };
    void *h; unsigned int dom;
    int rc = init(app, "aot-probe", 3, keys, vals, &h, &dom);
    if (rc) { fprintf(stderr, "coreclr_initialize failed 0x%x\n", rc); return 4; }
    unsigned int exitcode = 0;
    rc = exec(h, dom, 0, NULL, app, &exitcode);
    fprintf(stderr, "host: execute rc=0x%x exit=%u\n", rc, exitcode);
    return (int)exitcode;
}
