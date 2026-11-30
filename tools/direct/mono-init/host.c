/* Lanner Direct, mono-init: a minimal host on the CoreCLR hosting API, the calls Direct's engine makes on Mono
   (coreclr_initialize with TRUSTED_PLATFORM_ASSEMBLIES = every dll of the folders by full path), so a test runs our
   managed code under a Mono runtime pack without the engine. GPLv3, ours.

     host RUNTIME_LIB FRAMEWORK_DIR APP.dll [args for Main ...]

   HOST_PROPS="key=value;key=value"   extra runtime properties (for example STARTUP_HOOKS=/path/Hook.dll, what
                                      Direct puts in direct.properties)
   HOST_MONO_OPTIONS="a b c"          to mono_jit_parse_options before the runtime starts (what
                                      DROIDDECK_DIRECT_MONO_OPTIONS does) */
#include <dirent.h>
#include <dlfcn.h>
#include <libgen.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

typedef int (*init_fn)(const char *, const char *, int, const char **, const char **, void **, unsigned int *);
typedef int (*exec_fn)(void *, unsigned int, int, const char **, const char *, unsigned int *);

static void add_dlls(char **tpa, size_t *cap, const char *dir)
{
    DIR *d = opendir(dir);
    struct dirent *e;
    while (d && (e = readdir(d))) {
        size_t n = strlen(e->d_name);
        if (n > 4 && !strcmp(e->d_name + n - 4, ".dll")) {
            size_t need = strlen(*tpa) + strlen(dir) + n + 3;
            if (need > *cap) {
                *cap = need * 2;
                *tpa = realloc(*tpa, *cap);
            }
            strcat(*tpa, dir);
            strcat(*tpa, "/");
            strcat(*tpa, e->d_name);
            strcat(*tpa, ":");
        }
    }
    if (d)
        closedir(d);
}

int main(int argc, char **argv)
{
    if (argc < 4) {
        fprintf(stderr, "usage: host RUNTIME_LIB FRAMEWORK_DIR APP.dll [args]\n");
        return 2;
    }
    void *lib = dlopen(argv[1], RTLD_NOW | RTLD_GLOBAL);
    if (!lib) {
        fprintf(stderr, "host: dlopen: %s\n", dlerror());
        return 3;
    }
    init_fn init = (init_fn)dlsym(lib, "coreclr_initialize");
    exec_fn exec = (exec_fn)dlsym(lib, "coreclr_execute_assembly");
    if (!init || !exec) {
        fprintf(stderr, "host: %s has no CoreCLR hosting API\n", argv[1]);
        return 3;
    }
    const char *opts = getenv("HOST_MONO_OPTIONS");
    void (*parse)(int, char **) = (void (*)(int, char **))dlsym(lib, "mono_jit_parse_options");
    if (opts && *opts && parse) {
        char *copy = strdup(opts), *save = NULL, *list[64];
        int n = 0;
        for (char *t = strtok_r(copy, " ", &save); t && n < 64; t = strtok_r(NULL, " ", &save))
            list[n++] = t;
        parse(n, list);
        fprintf(stderr, "host: Mono options: %s\n", opts);
    }
    char *app = realpath(argv[3], NULL);
    if (!app) {
        perror(argv[3]);
        return 2;
    }
    char *app_copy = strdup(app);
    const char *app_dir = dirname(app_copy);
    size_t cap = 1 << 16;
    char *tpa = calloc(1, cap);
    add_dlls(&tpa, &cap, app_dir);
    add_dlls(&tpa, &cap, argv[2]);

    const char *keys[32] = { "TRUSTED_PLATFORM_ASSEMBLIES", "NATIVE_DLL_SEARCH_DIRECTORIES", "APP_CONTEXT_BASE_DIRECTORY" };
    const char *vals[32] = { tpa, argv[2], app_dir };
    int count = 3;
    const char *props = getenv("HOST_PROPS");
    if (props && *props) {
        char *copy = strdup(props), *save = NULL;
        for (char *t = strtok_r(copy, ";", &save); t && count < 32; t = strtok_r(NULL, ";", &save)) {
            char *eq = strchr(t, '=');
            if (!eq)
                continue;
            *eq = 0;
            keys[count] = t;
            vals[count++] = eq + 1;
        }
    }
    void *handle;
    unsigned int domain;
    int rc = init(app, "lanner-mono-init", count, keys, vals, &handle, &domain);
    if (rc) {
        fprintf(stderr, "host: coreclr_initialize failed 0x%x\n", rc);
        return 4;
    }
    unsigned int exit_code = 0;
    rc = exec(handle, domain, argc - 4, (const char **)argv + 4, app, &exit_code);
    if (rc) {
        fprintf(stderr, "host: coreclr_execute_assembly failed 0x%x\n", rc);
        return 5;
    }
    return (int)exit_code;
}
