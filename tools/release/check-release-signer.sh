#!/usr/bin/env bash
# Fails unless an APK may be published as a Lanner release.
#   check-release-signer.sh <apk>
# - Any signer that is the public AOSP test key fails it, unless LANNER_ALLOW_TESTKEY_RELEASE=1 (a temporary,
#   explicit choice by the owner while no release key exists) and no release key is pinned.
# - When keystore/lanner-release-signer.sha256 exists, the APK's current signer must be exactly that key.
# BUILD_TOOLS (a build-tools directory) or ANDROID_HOME must say where apksigner is.
set -euo pipefail

die() { echo "::error::$*" >&2; exit 1; }
[ $# -eq 1 ] && [ -f "$1" ] || die "usage: check-release-signer.sh <apk>"
apk=$1
here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)
TESTKEY_SHA256=a40da80a59d170caa950cf15c18c454d47a39b26989d8b640ecd745ba71bf5dc

apksigner=
if [ -n "${BUILD_TOOLS:-}" ] && [ -x "$BUILD_TOOLS/apksigner" ]; then apksigner="$BUILD_TOOLS/apksigner"
elif [ -n "${ANDROID_HOME:-}" ]; then apksigner=$(find "$ANDROID_HOME/build-tools" -name apksigner 2>/dev/null | sort -V | tail -n1)
fi
[ -n "$apksigner" ] && [ -x "$apksigner" ] || die "apksigner not found (set BUILD_TOOLS or ANDROID_HOME)"

certs=$("$apksigner" verify --min-sdk-version 28 --print-certs "$apk" 2>&1) || { echo "$certs" >&2; die "$apk does not verify"; }
signers=$(sed -n 's/^Signer #[0-9]* certificate SHA-256 digest: //p' <<<"$certs" | sort -u)
[ -n "$signers" ] || die "no signer certificate found in $apk"

pin=
if [ -s "$repo/keystore/lanner-release-signer.sha256" ]; then
  pin=$(tr -d ' \n' < "$repo/keystore/lanner-release-signer.sha256" | tr 'A-F' 'a-f')
  [[ $pin =~ ^[0-9a-f]{64}$ ]] || die "keystore/lanner-release-signer.sha256 is not a SHA-256 digest"
fi

if grep -qx "$TESTKEY_SHA256" <<<"$signers"; then
  if [ "${LANNER_ALLOW_TESTKEY_RELEASE:-}" = 1 ] && [ -z "$pin" ]; then
    echo "::warning::publishing an APK signed with the public test key, allowed by LANNER_ALLOW_TESTKEY_RELEASE"
  else
    die "release signing: this APK is signed with the public test key and cannot be published as a release"
  fi
fi
if [ -n "$pin" ] && [ "$signers" != "$pin" ]; then
  die "release signing: the APK's signer is [$(tr '\n' ' ' <<<"$signers")], not the pinned release key $pin"
fi
echo "release signing: signer(s) $(tr '\n' ' ' <<<"$signers")ok${pin:+ (pinned release key)}"
