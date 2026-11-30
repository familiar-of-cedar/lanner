#!/usr/bin/env bash
set -euo pipefail

# For this fork: REPO=familiar-of-cedar/lanner SIGNER_FILE=keystore/lanner-release-signer.sha256 [KEY_ONLY=1] tools/release/make-release-key.sh
# KEY_ONLY=1 makes the key and its digest only: nothing goes to GitHub, and the owner keeps the file (sign with it by hand).
REPO=${REPO:-Droid-Deck/DroidDeck}
SIGNER_FILE=${SIGNER_FILE:-keystore/release-signer.sha256}
KEY_ONLY=${KEY_ONLY:-}
ENVIRONMENTS=(signing-main release)
ALIAS=droiddeck
OUT=${DROIDDECK_KEY_DIR:-$HOME/droiddeck-release-key}
here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)

die() { echo "error: $*" >&2; exit 1; }
command -v keytool >/dev/null || die "keytool not found (Termux: pkg install openjdk-17)"
if [ -z "$KEY_ONLY" ]; then
command -v gh >/dev/null || die "gh not found"
gh auth status >/dev/null 2>&1 || die "gh is not logged in (gh auth login)"
fi
[ -e "$OUT/droiddeck-release.p12" ] && die "a key already exists in $OUT - there must only ever be one"
case "$OUT" in "$repo"|"$repo"/*) die "the key must not be made inside the repo" ;; esac
if [ -z "$KEY_ONLY" ]; then
  for env in "${ENVIRONMENTS[@]}"; do
    gh api "repos/$REPO/environments/$env" >/dev/null 2>&1 || die "GitHub environment '$env' does not exist yet"
  done
fi

umask 077
mkdir -p "$OUT"
KS="$OUT/droiddeck-release.p12"
KS_PW=$(head -c 60 /dev/urandom | base64 -w0 | tr -d '/+=')
KS_PW=${KS_PW:0:48}
[ ${#KS_PW} -ge 40 ] || die "could not make a password"
export KS_PW
printf '%s\n' "$KS_PW" > "$OUT/password.txt"

keytool -genkeypair -keystore "$KS" -storetype PKCS12 -alias "$ALIAS" \
  -keyalg RSA -keysize 4096 -validity 10950 -dname "CN=DroidDeck, O=The412Banner" \
  -storepass:env KS_PW -keypass:env KS_PW >/dev/null 2>&1 || die "keytool could not make the key"
listing=$(keytool -list -v -keystore "$KS" -storepass:env KS_PW -alias "$ALIAS")
SHA=$(awk '/SHA256:/ { print $2 }' <<<"$listing" | head -n1 | tr -d ':' | tr 'A-F' 'a-f')
[[ $SHA =~ ^[0-9a-f]{64}$ ]] || die "could not read the key's certificate digest"

if [ -z "$KEY_ONLY" ]; then
  for env in "${ENVIRONMENTS[@]}"; do
    base64 -w0 < "$KS" | gh secret set RELEASE_KEYSTORE_B64 --env "$env" -R "$REPO" >/dev/null
    printf '%s' "$KS_PW" | gh secret set RELEASE_STORE_PASSWORD --env "$env" -R "$REPO" >/dev/null
    echo "secrets set for environment: $env"
  done
fi
unset KS_PW

printf '%s\n' "$SHA" > "$repo/$SIGNER_FILE"
cat <<EOF

DroidDeck's signing key is made and in GitHub.

  Key:       $KS
  Password:  $OUT/password.txt
  Digest:    $SHA   (public - written to $SIGNER_FILE)

Now:
  1. Back up the folder $OUT (both files) to at least two safe places.
  2. Commit $SIGNER_FILE (only that file).
EOF
