#!/bin/sh
# Generates and builds the Steam shim, the proxy and their tests.
#   build.sh SDK_DIR OUT_DIR [host|android-arm64|linux-arm64]...
# SDK_DIR holds Valve's public Steamworks headers as steam/*.h and steam/steam_api.json (see fetch-sdk.sh for
# where they come from and on what terms). Nothing from SDK_DIR is copied into OUT_DIR's binaries except what
# the compiler takes from the headers.
#   host           shim, proxy, test double and tests for this machine (run them with tests/run.sh)
#   android-arm64  the shim for bionic (needs ANDROID_NDK_HOME or ~/Android/Sdk/ndk/*), layout check
#   linux-arm64    shim, proxy, test double and tests for glibc arm64 (CXX_ARM64, default aarch64-linux-gnu-g++)
# LIB_SDK_DIR, if set, is the SDK of the library the proxy will load: the coverage report then lists the
# differences between the two versions.
set -eu
sdk=$(cd "$1" && pwd) out=$2
shift 2
[ $# -gt 0 ] || set -- host
here=$(cd "$(dirname "$0")" && pwd)
mkdir -p "$out/gen"
out=$(cd "$out" && pwd)
python3 "$here/gen/steamgen.py" --json "$sdk/steam/steam_api.json" --out "$out/gen" \
    ${LIB_SDK_DIR:+--lib-json "$LIB_SDK_DIR/steam/steam_api.json"} \
    --entrypoints "$here/../../native-engine/steam-bridge/steamworks-net-entrypoints.txt"

# the client version of the library's SDK: the proxy creates the game's ISteamClient with it (docs/direct/steam-4.md, item 1)
if [ -n "${LIB_SDK_DIR:-}" ]; then
    libclient=$(sed -n 's/^#define STEAMCLIENT_INTERFACE_VERSION[[:space:]]*"\(SteamClient[0-9]*\)".*/\1/p' "$LIB_SDK_DIR/steam/isteamclient.h")
    [ -n "$libclient" ] || { echo "build.sh: no STEAMCLIENT_INTERFACE_VERSION in $LIB_SDK_DIR/steam/isteamclient.h" >&2; exit 1; }
    printf '#define LANNER_LIB_CLIENT_VERSION "%s"\n' "$libclient" > "$out/gen/client_version.h"
else
    rm -f "$out/gen/client_version.h"
fi

flags="-std=c++17 -O2 -fPIC -fvisibility=hidden -fno-strict-aliasing -fno-exceptions -Wall -Wextra -Werror -Wno-unused-parameter -I$sdk -I$here/src -I$here/tests -I$out/gen"
jobs=${JOBS:-4}

compile() {  # compiler, dir, extra flags, sources...
    cxx=$1 dir=$2 extra=$3
    shift 3
    mkdir -p "$dir/obj"
    for src in "$@"; do
        obj="$dir/obj/$(basename "${src%.cpp}").o"
        echo "$src $obj"
    done | xargs -P "$jobs" -L 1 sh -c "$cxx $flags $extra -c \"\$0\" -o \"\$1\""
}

build_side() {  # compiler, dir, shim link flags, with tests (1/0)
    cxx=$1 dir=$2 shimlink=$3 tests=$4
    compile "$cxx" "$dir" "" "$out/gen/gen_shim.cpp" "$out/gen/gen_names.cpp" "$here/src/shim_core.cpp"
    $cxx -shared -o "$dir/libsteam_api.so" "$dir/obj/gen_shim.o" "$dir/obj/gen_names.o" "$dir/obj/shim_core.o" \
        -Wl,-soname,libsteam_api.so -Wl,-Bsymbolic -Wl,-z,defs -Wl,--gc-sections $shimlink
    # the probe makes the game's first Steam call (init) plus six read-only ones: CI and the first phone check
    $cxx $flags -o "$dir/steam-init-probe" "$here/tests/init_probe.cpp" -ldl $([ "$tests" = 1 ] || echo -static-libstdc++)
    [ "$tests" = 1 ] || return 0
    compile "$cxx" "$dir" "" "$out/gen/gen_proxy.cpp" "$here/src/proxy_main.cpp" "$out/gen/gen_mock.cpp" \
        "$here/tests/mock_core.cpp" "$out/gen/gen_test.cpp" "$here/tests/test_main.cpp" "$out/gen/gen_layout.cpp"
    $cxx -o "$dir/lanner-steam-proxy" "$dir/obj/gen_proxy.o" "$dir/obj/gen_names.o" "$dir/obj/proxy_main.o" -ldl -pthread
    # the launcher that starts the proxy in the container, reaps it and ties it to the engine process
    compile "$cxx" "$dir" "" "$here/src/lanner_steam_run.cpp"
    $cxx -o "$dir/lanner-steam-run" "$dir/obj/lanner_steam_run.o"
    $cxx -shared -o "$dir/libsteam_api_mock.so" "$dir/obj/gen_mock.o" "$dir/obj/mock_core.o" \
        -Wl,-soname,libsteam_api.so -Wl,-Bsymbolic -Wl,-z,defs -pthread
    $cxx -o "$dir/steam-roundtrip" "$dir/obj/gen_test.o" "$dir/obj/gen_names.o" "$dir/obj/test_main.o" -ldl -pthread
    $cxx -o "$dir/steam-layout" "$dir/obj/gen_layout.o"
    # the real-library check of the ISteamClient layout (tests/client_layout.sh): a thunk reader and a fake steamclient.so
    $cxx $flags -o "$dir/steam-client-layout" "$here/tests/client_layout.cpp" -ldl
    $cxx $flags -shared -o "$dir/fake-steamclient.so" "$here/tests/fake_steamclient.cpp"
}

for target in "$@"; do
    case $target in
    host)
        build_side "${CXX:-c++}" "$out/host" "-pthread" 1
        "$out/host/steam-layout" > "$out/gen/layout_expect.h"
        echo "host: $out/host ($(wc -l < "$out/gen/layout_expect.h") struct layouts recorded)"
        ;;
    android-arm64)
        ndk=${ANDROID_NDK_HOME:-$(ls -d "$HOME"/Android/Sdk/ndk/* 2>/dev/null | sort -V | tail -1)}
        cxx="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin/clang++ --target=aarch64-linux-android26"
        build_side "$cxx" "$out/android-arm64" "-static-libstdc++ -Wl,--exclude-libs,ALL -Wl,-S -llog" 0
        ;;
    linux-arm64)
        build_side "${CXX_ARM64:-aarch64-linux-gnu-g++}" "$out/linux-arm64" "-pthread" 1
        ;;
    *)
        echo "unknown target $target" >&2
        exit 64
        ;;
    esac
    # Struct layouts must be the same on every ABI the wire connects: the sizes this compiler computes are
    # asserted against the ones the host build printed.
    if [ "$target" != host ] && [ -s "$out/gen/layout_expect.h" ]; then
        case $target in android-arm64) lc=$cxx ;; *) lc=${CXX_ARM64:-aarch64-linux-gnu-g++} ;; esac
        printf '#include "steam/steam_api.h"\n#include "steam/steam_gameserver.h"\n#include "steam/steam_api_flat.h"\n#include "steam/isteamdualsense.h"\n#include "steam/steamnetworkingfakeip.h"\n#include "%s"\n' \
            "$out/gen/layout_expect.h" > "$out/gen/layout_check.cpp"
        $lc $flags -fsyntax-only "$out/gen/layout_check.cpp"
        echo "$target: $(wc -l < "$out/gen/layout_expect.h") struct layouts match the host's"
    fi
    echo "$target: $(nm -D --defined-only "$out/$target/libsteam_api.so" | grep -c ' T ') exported functions in libsteam_api.so"
done
