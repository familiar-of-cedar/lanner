#!/bin/sh
# Fetches the Steamworks SDK headers and steam_api.json the generator and the build read, into SDK_DIR/steam/.
#   fetch-sdk.sh SDK_DIR [which]
#     game     (default) SDK 1.60, the version Slay the Spire 2's Steamworks.NET 2024.8.0 binds: the shim is built
#              from this one, so it exports exactly the flat API the game's binding calls
#     library  SDK 1.65 (Steamworks.NET 2025.165.0), close to the linux-arm64 libsteam_api.so the native engine
#              loads today (Steamworks.NET.AnyCPU 2026.165.3): only for the skew report (build.sh LIB_SDK_DIR)
#
# Source: Valve's public SDK headers as Steamworks.NET (github.com/rlabrecque/Steamworks.NET, MIT for its own code)
# carries them in CodeGen/steam/ at each release tag. The headers and steam_api.json are Valve's, redistributable
# only under the Steamworks SDK licence terms: they are fetched at build time and never committed to this repo,
# and nothing of them is copied into the binaries except what a compiler takes from a header. Pinned by commit,
# and the json is checked against a sha256 so a moved tag cannot change what is built.
set -eu
dir=$1 which=${2:-game}
case $which in
game)    tag=2024.8.0   commit=a2fc889ab2672981ec3e6225d551d86ce6923121
         sum=124ae8d945a73695237b7a332b31868446c3f6ab9d8670c4625879ab121b0501 ;;
library) tag=2025.165.0 commit=ea51b029a5dbcb47a99d3c1fac930b811672ed32
         sum=62dea6bceade52a4d99b15da353210c222a7a31d86895d79797436324ff8bfe3 ;;
*) echo "fetch-sdk.sh: unknown SDK '$which' (game or library)" >&2; exit 64 ;;
esac
mkdir -p "$dir"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
git -C "$tmp" init -q
git -C "$tmp" remote add origin https://github.com/rlabrecque/Steamworks.NET
git -C "$tmp" fetch -q --depth 1 origin "refs/tags/$tag"
got=$(git -C "$tmp" rev-parse 'FETCH_HEAD^{commit}')
[ "$got" = "$commit" ] || { echo "fetch-sdk.sh: tag $tag is now $got, expected $commit" >&2; exit 1; }
git -C "$tmp" checkout -q FETCH_HEAD -- CodeGen/steam
have=$(sha256sum "$tmp/CodeGen/steam/steam_api.json" | cut -d' ' -f1)
[ "$have" = "$sum" ] || { echo "fetch-sdk.sh: steam_api.json sha256 $have, expected $sum" >&2; exit 1; }
rm -rf "$dir/steam"
mv "$tmp/CodeGen/steam" "$dir/steam"
echo "Steamworks SDK headers ($which: Steamworks.NET $tag, $commit) in $dir/steam"
