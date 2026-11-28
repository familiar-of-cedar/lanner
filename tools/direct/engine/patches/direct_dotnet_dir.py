#!/usr/bin/env python3
"""Lanner Direct: run the game's C# from a plain folder with the runtime found there, instead of from the pack.

    direct_dotnet_dir.py GODOT_SRC

Stock Godot 4.5.1 on Android loads the Mono runtime (`libmonosgen-2.0.so`, by bare name from the APK), starts it
with no properties, and feeds it every assembly as bytes read out of `res://.godot/mono/publish/<arch>/` through
a preload hook. The game's pack was exported for desktop, so it holds no such folder: its assemblies sit beside
the pack in the Steam library. An assembly loaded from bytes also has no path, so the runtime cannot find an
ahead-of-time image next to it, and each one costs a second copy in memory.

With DROIDDECK_DIRECT_DOTNET_DIR=<dir> set (any platform, export templates only):

  * `<dir>` is the assemblies folder (GodotSharpDirs::get_api_assemblies_dir()).
  * The runtime is `<dir>/libcoreclr.so` if it is there, else `<dir>/libmonosgen-2.0.so`, else (Android)
    `libmonosgen-2.0.so` from the APK. hostfxr is not used.
  * The runtime is started with TRUSTED_PLATFORM_ASSEMBLIES = every `*.dll` in `<dir>` (full paths), APP_PATHS,
    APP_CONTEXT_BASE_DIRECTORY and NATIVE_DLL_SEARCH_DIRECTORIES = `<dir>` (plus DROIDDECK_DIRECT_NATIVE_DIRS,
    colon separated, searched first), and every `key=value` line of `<dir>/direct.properties` (runtime knobs such
    as System.GC.Concurrent or System.Globalization.Invariant). So assemblies are mapped from their files, a
    P/Invoke library such as libsteam_api64.so is found in those folders, and Mono finds `<Name>.dll.so`
    ahead-of-time images beside `<Name>.dll`.
  * Mono only, before start: DROIDDECK_DIRECT_MONO_OPTIONS (space separated, to mono_jit_parse_options) and
    DROIDDECK_DIRECT_MONO_AOT_MODE (the MonoAotMode number, to mono_jit_set_aot_mode). Unset = Mono's default:
    use an image where there is one, JIT the rest.

Unset changes nothing. Fails unless each anchor is found exactly once.
"""
import os
import sys

MARK = "// Lanner Direct (direct_dotnet_dir.py)"


def sub(src, old, new, what):
    if src.count(old) != 1:
        raise SystemExit("direct_dotnet_dir: expected %s exactly once, found %d" % (what, src.count(old)))
    return src.replace(old, new)


DIRS_OLD = """#ifdef ANDROID_ENABLED
		api_assemblies_dir = packed_path;
		print_verbose(".NET: Android platform detected. Setting api_assemblies_dir directly to pck path: " + api_assemblies_dir);
#else
		if (DirAccess::exists(packed_path)) {"""

DIRS_NEW = """		""" + MARK + """
		const String droiddeck_direct_dir = OS::get_singleton()->get_environment("DROIDDECK_DIRECT_DOTNET_DIR");
		if (!droiddeck_direct_dir.is_empty()) {
			api_assemblies_dir = droiddeck_direct_dir;
			print_line("direct: .NET assemblies from " + api_assemblies_dir + " (DROIDDECK_DIRECT_DOTNET_DIR)");
		} else
#ifdef ANDROID_ENABLED
		{
			api_assemblies_dir = packed_path;
			print_verbose(".NET: Android platform detected. Setting api_assemblies_dir directly to pck path: " + api_assemblies_dir);
		}
#else
		if (DirAccess::exists(packed_path)) {"""

HELPERS_ANCHOR = """coreclr_create_delegate_fn coreclr_create_delegate = nullptr;
coreclr_initialize_fn coreclr_initialize = nullptr;
"""

HELPERS = HELPERS_ANCHOR + """
""" + MARK + """
void *droiddeck_direct_runtime_lib = nullptr;
bool droiddeck_direct_runtime_is_mono = false;

String droiddeck_direct_dir() {
	return OS::get_singleton()->get_environment("DROIDDECK_DIRECT_DOTNET_DIR");
}
"""

MONOSGEN_OLD = """	// so we assume it exists and use only the name to dlopen it.
	return "libmonosgen-2.0.so";
"""

MONOSGEN_NEW = """	// so we assume it exists and use only the name to dlopen it.
	""" + MARK + """: a runtime in the Direct folder wins over the APK's.
	if (!droiddeck_direct_dir().is_empty() && FileAccess::exists(droiddeck_direct_dir().path_join("libmonosgen-2.0.so"))) {
		return droiddeck_direct_dir().path_join("libmonosgen-2.0.so");
	}
	return "libmonosgen-2.0.so";
"""

LOAD_OLD = """	err = OS::get_singleton()->get_dynamic_library_symbol_handle(lib, "coreclr_create_delegate", symbol);
	ERR_FAIL_COND_V(err != OK, false);
	coreclr_create_delegate = (coreclr_create_delegate_fn)symbol;

#ifdef ANDROID_ENABLED
"""

LOAD_NEW = """	err = OS::get_singleton()->get_dynamic_library_symbol_handle(lib, "coreclr_create_delegate", symbol);
	ERR_FAIL_COND_V(err != OK, false);
	coreclr_create_delegate = (coreclr_create_delegate_fn)symbol;

	""" + MARK + """: assemblies come from files, so the preload hook and its Mono-only symbols are not needed
	// (and CoreCLR has none of them).
	if (!droiddeck_direct_dir().is_empty()) {
		droiddeck_direct_runtime_lib = lib;
		// Desktop Mono runtime packs name their library libcoreclr.so, so ask the library what it is.
		void *mono_symbol = nullptr;
		is_monovm = OS::get_singleton()->get_dynamic_library_symbol_handle(lib, "mono_jit_parse_options", mono_symbol, true) == OK && mono_symbol != nullptr;
		droiddeck_direct_runtime_is_mono = is_monovm;
		print_line("direct: .NET runtime " + coreclr_path + (is_monovm ? " (Mono)" : " (CoreCLR)"));
		return (coreclr_initialize && coreclr_create_delegate);
	}

#ifdef ANDROID_ENABLED
"""

INIT_OLD = """	int rc = coreclr_initialize(nullptr, nullptr, 0, nullptr, nullptr, &coreclr_handle, &domain_id);
	ERR_FAIL_COND_V_MSG(rc != 0, nullptr, ".NET: Failed to initialize CoreCLR.");
"""

INIT_NEW = """	int rc = 0;
	""" + MARK + """
	const String direct_dir = droiddeck_direct_dir();
	if (!direct_dir.is_empty()) {
		Vector<String> dlls;
		{
			Ref<DirAccess> da = DirAccess::open(direct_dir);
			ERR_FAIL_COND_V_MSG(da.is_null(), nullptr, "direct: cannot list " + direct_dir);
			da->list_dir_begin();
			for (String n = da->get_next(); !n.is_empty(); n = da->get_next()) {
				if (!da->current_is_dir() && n.to_lower().ends_with(".dll")) {
					dlls.push_back(direct_dir.path_join(n));
				}
			}
			da->list_dir_end();
			dlls.sort();
		}
		String native_dirs = direct_dir;
		const String extra_native = OS::get_singleton()->get_environment("DROIDDECK_DIRECT_NATIVE_DIRS");
		if (!extra_native.is_empty()) {
			native_dirs = extra_native + ":" + native_dirs;
		}
		Vector<CharString> keys;
		Vector<CharString> values;
		auto add = [&](const String &k, const String &v) {
			keys.push_back(k.utf8());
			values.push_back(v.utf8());
		};
		add("TRUSTED_PLATFORM_ASSEMBLIES", String(":").join(dlls));
		add("APP_PATHS", direct_dir);
		add("APP_CONTEXT_BASE_DIRECTORY", direct_dir + "/");
		add("NATIVE_DLL_SEARCH_DIRECTORIES", native_dirs);
		int from_file = 0;
		{
			Ref<FileAccess> pf = FileAccess::open(direct_dir.path_join("direct.properties"), FileAccess::READ);
			if (pf.is_valid()) {
				while (!pf->eof_reached()) {
					const String line = pf->get_line().strip_edges();
					const int eq = line.find_char('=');
					if (line.is_empty() || line.begins_with("#") || eq <= 0) {
						continue;
					}
					add(line.substr(0, eq).strip_edges(), line.substr(eq + 1).strip_edges());
					from_file++;
				}
			}
		}
		if (droiddeck_direct_runtime_is_mono && droiddeck_direct_runtime_lib) {
			void *sym = nullptr;
			const String mono_options = OS::get_singleton()->get_environment("DROIDDECK_DIRECT_MONO_OPTIONS");
			if (!mono_options.is_empty() && OS::get_singleton()->get_dynamic_library_symbol_handle(droiddeck_direct_runtime_lib, "mono_jit_parse_options", sym, true) == OK && sym) {
				const Vector<String> parts = mono_options.split(" ", false);
				Vector<CharString> held;
				Vector<char *> argv;
				for (const String &p : parts) {
					held.push_back(p.utf8());
				}
				for (CharString &c : held) {
					argv.push_back(c.ptrw());
				}
				((void (*)(int, char **))sym)(argv.size(), argv.ptrw());
				print_line("direct: Mono options: " + mono_options);
			}
			const String aot_mode = OS::get_singleton()->get_environment("DROIDDECK_DIRECT_MONO_AOT_MODE");
			if (!aot_mode.is_empty() && OS::get_singleton()->get_dynamic_library_symbol_handle(droiddeck_direct_runtime_lib, "mono_jit_set_aot_mode", sym, true) == OK && sym) {
				((void (*)(int))sym)(aot_mode.to_int());
				print_line("direct: Mono AOT mode " + aot_mode);
			}
		}
		Vector<const char *> key_ptrs;
		Vector<const char *> value_ptrs;
		for (int i = 0; i < keys.size(); i++) {
			key_ptrs.push_back(keys[i].get_data());
			value_ptrs.push_back(values[i].get_data());
		}
		const CharString exe = direct_dir.path_join(assembly_name).utf8();
		print_line(vformat("direct: starting the runtime with %d assemblies, native folders %s, %d properties from direct.properties", dlls.size(), native_dirs, from_file));
		rc = coreclr_initialize(exe.get_data(), "godot", key_ptrs.size(), key_ptrs.ptrw(), value_ptrs.ptrw(), &coreclr_handle, &domain_id);
	} else {
		rc = coreclr_initialize(nullptr, nullptr, 0, nullptr, nullptr, &coreclr_handle, &domain_id);
	}
	ERR_FAIL_COND_V_MSG(rc != 0, nullptr, ".NET: Failed to initialize CoreCLR.");
"""

HOSTFXR_OLD = """	if (load_hostfxr(hostfxr_dll_handle)) {
		godot_plugins_initialize = initialize_hostfxr_and_godot_plugins(runtime_initialized);"""

HOSTFXR_NEW = """#ifdef TOOLS_ENABLED
	const bool droiddeck_direct = false;
#else
	const bool droiddeck_direct = !droiddeck_direct_dir().is_empty(); """ + MARK + """: no hostfxr
#endif
	if (!droiddeck_direct && load_hostfxr(hostfxr_dll_handle)) {
		godot_plugins_initialize = initialize_hostfxr_and_godot_plugins(runtime_initialized);"""


def main():
    if len(sys.argv) != 2:
        raise SystemExit(__doc__)
    root = sys.argv[1]
    dirs = os.path.join(root, "modules", "mono", "godotsharp_dirs.cpp")
    gd = os.path.join(root, "modules", "mono", "mono_gd", "gd_mono.cpp")
    with open(dirs, encoding="utf-8") as f:
        d = f.read()
    with open(gd, encoding="utf-8") as f:
        g = f.read()
    if MARK in d or MARK in g:
        raise SystemExit("direct_dotnet_dir: already applied")
    d = sub(d, DIRS_OLD, DIRS_NEW, "the Android assemblies folder")
    g = sub(g, HELPERS_ANCHOR, HELPERS, "the coreclr function pointers")
    g = sub(g, MONOSGEN_OLD, MONOSGEN_NEW, "find_monosgen's Android branch")
    g = sub(g, LOAD_OLD, LOAD_NEW, "load_coreclr's symbol lookups")
    g = sub(g, INIT_OLD, INIT_NEW, "the coreclr_initialize call")
    g = sub(g, HOSTFXR_OLD, HOSTFXR_NEW, "the hostfxr attempt")
    with open(dirs, "w", encoding="utf-8") as f:
        f.write(d)
    with open(gd, "w", encoding="utf-8") as f:
        f.write(g)
    print("direct_dotnet_dir: patched", dirs, gd)


if __name__ == "__main__":
    main()
