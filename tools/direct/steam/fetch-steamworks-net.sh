#!/bin/sh
# Fetches Steamworks.NET 2024.8.0's managed builds (the version the game's binding was built from) into OUT_DIR:
#   OUT_DIR/linux-x64/Steamworks.NET.dll    Linux/macOS build: binds `steam_api`, callback structs packed to 4 bytes
#   OUT_DIR/windows-x64/Steamworks.NET.dll  Windows build: binds `steam_api64`, packed to 8. TEST INPUT ONLY: stands
#                                           in for the Windows depot's own copy, which is not available here
#   OUT_DIR/LICENSE.txt                     Steamworks.NET's MIT licence
#   OUT_DIR/steamworks-net.json             {release, zip_sha256, linux_dll_sha256}: what app/build.gradle records in the APK
#                                           (-PdirectSteamworksNetDir=OUT_DIR) and the host's compose-time check compares against
#   fetch-steamworks-net.sh OUT_DIR
#
# Source: the project's GitHub release asset Steamworks.NET-Standalone_2024.8.0.zip (MIT). The zip also carries Valve's
# native libraries, which are NOT extracted; only the two managed assemblies and the licence are. Pinned by sha256.
# Nothing here is committed to the repo; the build/compose steps fetch it and ship the Linux DLL beside the shim.
set -eu
out=$1
url=https://github.com/rlabrecque/Steamworks.NET/releases/download/2024.8.0/Steamworks.NET-Standalone_2024.8.0.zip
sum=08094d1372c6d793d6b5b87c59f1362a10fe8580acb1db6bfaf081a511f6758c
mkdir -p "$out/linux-x64" "$out/windows-x64"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
curl -fsSL -o "$tmp/sw.zip" "$url"
echo "$sum  $tmp/sw.zip" | sha256sum -c - >/dev/null || { echo "fetch-steamworks-net.sh: the release zip does not match its pinned sha256" >&2; exit 1; }
unzip -q -j -o "$tmp/sw.zip" "OSX-Linux-x64/Steamworks.NET.dll" -d "$out/linux-x64"
unzip -q -j -o "$tmp/sw.zip" "Windows-x64/Steamworks.NET.dll" -d "$out/windows-x64"
unzip -q -j -o "$tmp/sw.zip" "LICENSE.txt" -d "$out"
# The Linux assembly is a pure function of the pinned zip; pinning it too makes a changed extraction fail loudly.
dllsum=7ea3fb92edce2b606f9f8695483e1c20270470a63af3aed1b30a20a1be9fcbfc
echo "$dllsum  $out/linux-x64/Steamworks.NET.dll" | sha256sum -c - >/dev/null || { echo "fetch-steamworks-net.sh: linux-x64/Steamworks.NET.dll does not match its pinned sha256" >&2; exit 1; }
printf '{"release": "2024.8.0", "zip_sha256": "%s", "linux_dll_sha256": "%s", "license": "MIT"}\n' "$sum" "$dllsum" > "$out/steamworks-net.json"
echo "Steamworks.NET 2024.8.0 managed builds in $out (linux-x64: binds steam_api, pack 4; windows-x64: steam_api64, pack 8)"
