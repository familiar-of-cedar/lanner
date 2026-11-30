#!/usr/bin/env bash
# Lanner Direct: the local fast path (docs/devloop/devloop-2.md). One command builds what this checkout changed and
# leaves an installable lab APK with the files a lab run needs. CI stays the gate before a merge.
#
#   tools/direct/dev.sh                 engine (incremental), aar, kit, host, APK; prints the output folder
#   tools/direct/dev.sh --donor X       X = an APK file or a Build APK run id (default: the newest green Build APK
#                                       run on a commit this checkout descends from, kept in $DIRECT_WORK/donor)
#   tools/direct/dev.sh --no-steam      do not build the bionic Steam shim
#   tools/direct/dev.sh --lab-sideload  a lab-flavoured APK (versionName suffix -labsideload) that may load the engine
#                                       library from the app's files folder; see the security note in devloop-2.md
#   tools/direct/dev.sh desktop         the desktop engine and its kit, for tools/direct/preflight.sh
#   tools/direct/dev.sh env             print the environment the other Direct scripts need on this machine
#
# The APK is the donor with this checkout's dex files, manifest, resources, own native libraries, engine library
# and tree-built assets put in (tools/direct/graft_apk.py), aligned and signed with keystore/testkey.p12, the key
# CI signs every fork build with. Changes outside what a graft covers are listed as a warning: those need CI.
#
# Environment: DIRECT_WORK (default ~/.cache/lanner-direct), DIRECT_JOBS, ANDROID_HOME, JAVA_HOME (JDK 17),
# DIRECT_SCONS, DOTNET; each is found on this machine when unset.
# Exit 75: not enough free memory to build without hurting the other services on this machine. The build runs in a
# systemd scope capped at 12 GB (DIRECT_MEMORY_MAX), with temp files under $DIRECT_WORK/tmp, never /tmp.
set -euo pipefail
REPO=$(cd "$(dirname "$0")/../.." && pwd)
W=${DIRECT_WORK:-$HOME/.cache/lanner-direct}
NDK_VER=28.1.13356709
LAB_SIGNER=a40da80a59d170caa950cf15c18c454d47a39b26989d8b640ecd745ba71bf5dc

first() { for c in "$@"; do if [ -n "$c" ] && [ -e "$c" ]; then echo "$c"; return 0; fi; done; return 1; }
export ANDROID_HOME=${ANDROID_HOME:-$HOME/Android/Sdk}
if ! "${JAVA_HOME:-/nonexistent}/bin/java" -version 2>&1 | grep -q 'version "17'; then
  JAVA_HOME=$(first /usr/lib/jvm/java-17-openjdk-amd64 /usr/lib/jvm/temurin-17-jdk-amd64 "$HOME/.local/share/mise/installs/java/temurin-17") \
    || { echo "dev.sh: no JDK 17; set JAVA_HOME" >&2; exit 1; }
fi
export JAVA_HOME
DIRECT_SCONS=${DIRECT_SCONS:-$(command -v scons || first "$W/venv/bin/scons" "$HOME/projects/droiddeck/output/direct/engine/venv/bin/scons" || true)}
DOTNET=${DOTNET:-$(command -v dotnet || first "$HOME/.dotnet-direct/sdk/dotnet" "$HOME/.dotnet/dotnet" || true)}
[ -n "$DIRECT_SCONS" ] || { echo "dev.sh: no scons; python3 -m venv $W/venv && $W/venv/bin/pip install scons" >&2; exit 1; }
[ -n "$DOTNET" ] || { echo "dev.sh: no .NET 9 SDK; set DOTNET" >&2; exit 1; }
export DIRECT_SCONS DOTNET DIRECT_WORK=$W GITHUB_ACTIONS=false
BT=$(find "$ANDROID_HOME/build-tools" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -1)

if [ "${1:-}" = env ]; then
  printf 'export %s=%q\n' ANDROID_HOME "$ANDROID_HOME" JAVA_HOME "$JAVA_HOME" DIRECT_SCONS "$DIRECT_SCONS" DOTNET "$DOTNET" DIRECT_WORK "$W" GITHUB_ACTIONS false
  exit 0
fi

ARGS=("$@")
if [ "${1:-}" = desktop ]; then
  # the desktop engine and CoreCLR kit tools/direct/preflight.sh runs its engine checks on
  exec 9> "$W/.lock"; flock 9
  mkdir -p "$W/logs"
  DIRECT_TAIL=40 "$REPO/tools/direct/engine/build.sh" linux-x86_64 > "$W/logs/dev-desktop.log" 2>&1 || { tail -30 "$W/logs/dev-desktop.log" >&2; exit 1; }
  DIRECT_KIT_CORECLR=1 "$REPO/tools/direct/engine/build_kit.sh" linux-x64 > "$W/logs/dev-desktop-kit.log" 2>&1 || { tail -30 "$W/logs/dev-desktop-kit.log" >&2; exit 1; }
  echo "desktop engine: $W/out/linux-x86_64/godot, peak memory $(peak_mb)"
  exit 0
fi

donor= steam=1 sideload=0
while [ $# -gt 0 ]; do
  case "$1" in
    --donor) donor=$2; shift 2 ;;
    --no-steam) steam=0; shift ;;
    --lab-sideload) sideload=1; shift ;;
    *) echo "dev.sh: unknown argument $1" >&2; exit 2 ;;
  esac
done

# This desktop also runs live services, and its /tmp is RAM (tmpfs): on 2026-11-30 builds started with about 1 GB
# free got those services killed by the kernel. So: temp files on disk, a free-memory check, and the whole build
# in a memory-capped scope so that the build is what gets throttled or killed. DIRECT_MIN_FREE_MB=0 and
# DIRECT_NO_SCOPE=1 turn the two off.
export TMPDIR=$W/tmp GRADLE_OPTS="${GRADLE_OPTS:-} -Djava.io.tmpdir=$W/tmp"
mkdir -p "$TMPDIR"
need=${DIRECT_MIN_FREE_MB:-6000}
avail=$(( $(awk '/MemAvailable/{print $2}' /proc/meminfo) / 1024 ))
if [ "$avail" -lt "$need" ]; then
  echo "dev.sh: only $avail MB of memory available (want $need); not starting. /tmp is RAM on this machine: look there first (du -sh /tmp/* | sort -h | tail)." >&2
  exit 75
fi
if [ -z "${DIRECT_IN_SCOPE:-}" ] && [ -z "${DIRECT_NO_SCOPE:-}" ] && command -v systemd-run > /dev/null \
   && systemd-run --user --scope -q -p MemoryMax=1G true 2> /dev/null; then
  export DIRECT_IN_SCOPE=1
  exec systemd-run --user --scope -q -p MemoryMax="${DIRECT_MEMORY_MAX:-12G}" -p MemoryHigh="${DIRECT_MEMORY_HIGH:-10G}" -p MemorySwapMax=0 nice "$0" "${ARGS[@]}"
fi
# If memory runs out anyway, the kernel should pick this build, not a live service.
echo 900 > /proc/self/oom_score_adj 2> /dev/null || true
peak_mb() { local f=/sys/fs/cgroup$(sed -n 's/^0:://p' /proc/self/cgroup)/memory.peak; [ -n "${DIRECT_IN_SCOPE:-}" ] && [ -r "$f" ] && echo "$(( $(cat "$f") / 1048576 )) MB" || echo "not measured (no scope)"; }

mkdir -p "$W/logs" "$W/donor" "$W/stamps"
exec 9> "$W/.lock"
flock -n 9 || { echo "dev.sh: another build is using $W; waiting"; flock 9; }

T0=$(date +%s.%N); TIMES=()
stage() { # name, command...: runs it with its output in a log, records seconds
  local name=$1 s e; shift
  s=$(date +%s.%N)
  if ! "$@" > "$W/logs/dev-$name.log" 2>&1; then
    echo "dev.sh: $name FAILED; last lines of $W/logs/dev-$name.log:" >&2; grep -v '^w: ' "$W/logs/dev-$name.log" | tail -30 >&2; exit 1
  fi
  e=$(date +%s.%N)
  TIMES+=("$(printf '%-10s %6.1f s' "$name" "$(echo "$e - $s" | bc)")")
  echo "${TIMES[-1]}"
}
skip() { TIMES+=("$(printf '%-10s %6s    (%s)' "$1" skipped "$2")"); echo "${TIMES[-1]}"; }

key=$("$REPO/tools/direct/engine/engine_key.sh" android)
have=$(cat "$W/stamps/engine-key" 2>/dev/null || true)
if [ "$key" = "$have" ] && [ -s "$W/out/android-arm64/libgodot_android.so" ] && [ -s "$W/out/aar/godot-lib.template_release.aar" ] \
   && [ -s "$W/out/kit-android-arm64-mono/kit.json" ]; then
  skip engine "engine key $key unchanged"
else
  command rm -f "$W/stamps/engine-key"
  DIRECT_TAIL=40 stage engine "$REPO/tools/direct/engine/build.sh" android-arm64
  stage aar "$REPO/tools/direct/engine/build.sh" aar
  stage kit "$REPO/tools/direct/engine/build_kit.sh" android-arm64
  echo "$key" > "$W/stamps/engine-key"
fi

[ -f "$REPO/external/MaliBridge/scripts/build-server-android.sh" ] || git -C "$REPO" submodule update --init external/MaliBridge > /dev/null
[ -s "$W/swnet/steamworks-net.json" ] || stage swnet sh "$REPO/tools/direct/steam/fetch-steamworks-net.sh" "$W/swnet"
props=(-PdirectEngineAar="$W/out/aar/godot-lib.template_release.aar" -PdirectKitDir="$W/out/kit-android-arm64-mono"
       -PdirectSteamworksNetDir="$W/swnet" -PndkVersion="$NDK_VER")
[ "$sideload" = 1 ] && props+=(-PdirectLabSideload=true)
host() { ( cd "$REPO" && nice ./gradlew --console=plain :app:mergeDexRelease :app:processReleaseResources :app:stripReleaseDebugSymbols :app:mergeReleaseAssets "${props[@]}" ); }
stage host host

find_donor() {
  local run sha d
  if [ -f "$donor" ]; then DONOR_APK=$donor; DONOR_DESC="file $donor"; return; fi
  if [ -z "$donor" ]; then
    while read -r run sha; do
      if git -C "$REPO" merge-base --is-ancestor "$sha" HEAD 2>/dev/null; then donor=$run; DONOR_SHA=$sha; break; fi
    done < <(gh run list -R "${DIRECT_CI_REPO:-familiar-of-cedar/lanner}" --workflow build.yml --status success --limit 40 \
               --json databaseId,headSha --jq '.[] | "\(.databaseId) \(.headSha)"' 2>/dev/null || true)
  fi
  if [ -z "$donor" ]; then
    d=$(ls -1t "$W/donor" 2>/dev/null | head -1)
    [ -n "$d" ] || { echo "dev.sh: no donor APK: give --donor <apk or Build APK run id>" >&2; exit 1; }
    donor=$d; echo "dev.sh: GitHub not reachable or no run found; using the donor already here ($d)"
  fi
  d=$W/donor/$donor
  if [ ! -s "$d/app-release.apk" ]; then
    command rm -rf "$d.part"; gh run download "$donor" -R "${DIRECT_CI_REPO:-familiar-of-cedar/lanner}" -n droiddeck-apk -D "$d.part"
    mkdir -p "$d" && command mv -f "$(find "$d.part" -name '*.apk' | head -1)" "$d/app-release.apk" && command rm -rf "$d.part"
    gh run view "$donor" -R "${DIRECT_CI_REPO:-familiar-of-cedar/lanner}" --json headSha --jq .headSha > "$d/HEAD_SHA" 2>/dev/null || true
  fi
  DONOR_APK=$d/app-release.apk; DONOR_SHA=${DONOR_SHA:-$(cat "$d/HEAD_SHA" 2>/dev/null || true)}; DONOR_DESC="Build APK run $donor (${DONOR_SHA:0:9})"
}
DONOR_SHA=
find_donor

OUT=$W/out/apk; command rm -rf "$OUT.new"; mkdir -p "$OUT.new"
B=$REPO/app/build/intermediates
libs=$(dirname "$(find "$B/stripped_native_libs/release" -path '*/arm64-v8a/libgodot_android.so' | head -1)")
graft() {
  local stage_libs=$W/graft-libs; command rm -rf "$stage_libs"; mkdir -p "$stage_libs"
  # The app's own native libraries come from the donor unless their sources changed since the donor's commit: a
  # local NDK build of unchanged C++ would only add a difference to a lab run.
  if [ -z "$DONOR_SHA" ] || ! git -C "$REPO" diff --quiet "$DONOR_SHA" -- app/src/main/cpp app/src/main/jniLibs 2>/dev/null \
     || [ "$(git -C "$REPO" rev-parse "$DONOR_SHA:external/MaliBridge" 2>/dev/null)" != "$(git -C "$REPO/external/MaliBridge" rev-parse HEAD 2>/dev/null)" ]; then
    command cp -f "$libs"/*.so "$stage_libs/"; echo "native libraries: built here (their sources changed since the donor)"
  else
    echo "native libraries: the donor's (sources unchanged), except the engine"
  fi
  # the library exactly as build.sh stripped it, so its build id is the one in godot.syms
  command cp -f "$W/out/android-arm64/libgodot_android.so" "$stage_libs/libgodot_android.so"
  python3 "$REPO/tools/direct/graft_apk.py" --donor "$DONOR_APK" --dex "$B/dex/release/mergeDexRelease" \
    --resources "$B/linked_resources_binary_format/release/processReleaseResources/linked-resources-binary-format-release.ap_" \
    --libs "$stage_libs" --assets "$B/assets/release/mergeReleaseAssets" --out "$OUT.new/unsigned.apk" --report "$OUT.new/graft-report.json"
  "$BT/zipalign" -p -f 4 "$OUT.new/unsigned.apk" "$OUT.new/aligned.apk"
  "$BT/apksigner" sign --ks "$REPO/keystore/testkey.p12" --ks-type PKCS12 --ks-pass pass:android --ks-key-alias testkey --key-pass pass:android \
    --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true --out "$OUT.new/lanner-direct-local.apk" "$OUT.new/aligned.apk"
  command rm -f "$OUT.new/unsigned.apk" "$OUT.new/aligned.apk" "$OUT.new/lanner-direct-local.apk.idsig"
  "$BT/apksigner" verify --min-sdk-version 26 --print-certs "$OUT.new/lanner-direct-local.apk" | grep -q "SHA-256 digest: $LAB_SIGNER"
}
stage apk graft

command cp -f "$W/out/android-arm64/libgodot_android.so" "$W/out/android-arm64/godot.syms" "$OUT.new/"
command cp -f "$W/out/kit-android-arm64-mono/kit.json" "$W/out/kit-android-arm64-mono/Lanner.Direct.PreInit.dll" "$OUT.new/"
T=$ANDROID_HOME/ndk/$NDK_VER/toolchains/llvm/prebuilt/linux-x86_64
buildid=$("$T/bin/llvm-readelf" -n "$OUT.new/libgodot_android.so" | awk '/Build ID/{print $3}')
head -1 "$OUT.new/godot.syms" | grep -q "$buildid" || { echo "dev.sh: godot.syms is not for this library" >&2; exit 1; }
unzip -p "$OUT.new/lanner-direct-local.apk" lib/arm64-v8a/libgodot_android.so | cmp -s - "$OUT.new/libgodot_android.so" \
  || { echo "dev.sh: the APK's engine library is not the one built here" >&2; exit 1; }

steam_shim() {
  [ -s "$W/steam-sdk-game/steam/steam_api.json" ] || "$REPO/tools/direct/steam/fetch-sdk.sh" "$W/steam-sdk-game" game
  ANDROID_NDK_HOME=$ANDROID_HOME/ndk/$NDK_VER JOBS=6 sh "$REPO/tools/direct/steam/build.sh" "$W/steam-sdk-game" "$W/steam-out" android-arm64
  mkdir -p "$OUT.new/steam" && command cp -f "$W/steam-out/android-arm64/libsteam_api.so" "$OUT.new/steam/libsteam_api.so"
}
steam_key=$(cd "$REPO" && find tools/direct/steam -type f ! -path '*/tests/*' | LC_ALL=C sort | xargs sha256sum | sha256sum | cut -c1-16)
if [ "$steam" = 0 ]; then skip steam "--no-steam"
elif [ "$(cat "$W/stamps/steam-key" 2>/dev/null || true)" = "$steam_key" ] && [ -s "$W/steam-out/android-arm64/libsteam_api.so" ]; then
  mkdir -p "$OUT.new/steam" && command cp -f "$W/steam-out/android-arm64/libsteam_api.so" "$OUT.new/steam/libsteam_api.so"
  skip steam "tools/direct/steam unchanged; shim copied"
else
  command rm -f "$W/stamps/steam-key"; stage steam steam_shim; echo "$steam_key" > "$W/stamps/steam-key"
fi

uncovered=
if [ -n "$DONOR_SHA" ] && git -C "$REPO" cat-file -e "$DONOR_SHA" 2>/dev/null; then
  uncovered=$( { git -C "$REPO" diff --name-only "$DONOR_SHA"; git -C "$REPO" ls-files --others --exclude-standard; } | sort -u | grep -v -E \
    '^(docs/|\.github/|app/src/|tools/direct/|tools/native-engine/(modules|patches|bench)/|tools/linuxfs/overlay/usr/(local/bin/(droiddeck-|steam-compatibility)|bin/)|tools/(bench|ci|tests|render-check)/|[^/]*\.md$)' || true)
fi
total=$(echo "$(date +%s.%N) - $T0" | bc)
{
  echo "Lanner Direct local build, $(date -Is)"
  echo "checkout   $(git -C "$REPO" rev-parse --short=9 HEAD) on $(git -C "$REPO" rev-parse --abbrev-ref HEAD), tree $([ -z "$(git -C "$REPO" status --porcelain)" ] && echo clean || echo DIRTY)"
  echo "engine key $key   build id $buildid   kit $(sed -n 's/.*"runtime_pack": "\(.*\)",/\1/p' "$OUT.new/kit.json")"
  echo "donor      $DONOR_DESC, sha256 $(sha256sum "$DONOR_APK" | cut -d' ' -f1)"
  echo "signer     keystore/testkey.p12 (the public AOSP test key, in the repository), SHA-256 $LAB_SIGNER"
  [ "$sideload" = 1 ] && echo "flavour    LAB SIDELOAD: this APK may load files/direct-lab/libgodot_android.so (never for a normal install)"
  echo "graft      $(python3 -c 'import json,sys; r=json.load(open(sys.argv[1])); print(len(r["changed"]), "changed,", len(r["added"]), "added,", len(r["removed"]), "removed,", r["kept"], "as in the donor; changed:", " ".join(r["changed"][:12]))' "$OUT.new/graft-report.json")"
  [ -z "$uncovered" ] || { echo "NOT IN THIS APK (changed since the donor, outside what a graft covers; needs a CI build):"; echo "$uncovered" | sed 's/^/  /'; }
  echo "memory     peak of the whole build (engine, Gradle daemon, graft) $(peak_mb); load at the end $(cut -d' ' -f1-3 /proc/loadavg)"
  echo "stages:"; printf '  %s\n' "${TIMES[@]}"; printf '  %-10s %6.1f s\n' total "$total"
} > "$OUT.new/BUILD.txt"
( cd "$OUT.new" && find . -type f ! -name SHA256SUMS | LC_ALL=C sort | sed 's#^\./##' | xargs sha256sum > SHA256SUMS )
command rm -rf "$OUT"; command mv -f "$OUT.new" "$OUT"
cat "$OUT/BUILD.txt"
echo "install:   adb -s <serial> install -r --no-incremental $OUT/lanner-direct-local.apk"
echo "$OUT"
