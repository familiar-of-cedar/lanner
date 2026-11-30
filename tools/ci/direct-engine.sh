#!/usr/bin/env bash
# CI helpers for the Direct engine (docs/devloop/devloop-2.md).
#
#   direct-engine.sh plan                         engine keys, runs that already hold each artifact, SCons cache runs
#   direct-engine.sh resolve [wait-minutes]       run id that holds this tree's Android engine artifact (Build APK)
#   direct-engine.sh cache-restore TARGET [RUN]   unpack the SCons cache artifact of RUN into $DIRECT_WORK/scons-cache
#   direct-engine.sh cache-pack TARGET            pack the entries this build read or wrote
#   direct-engine.sh retry N CMD...               run CMD up to N times, waiting 15 s, 30 s, 60 s... in between
#
# Artifacts are looked up by name across branches of this repository only (never a fork's run).
set -euo pipefail
REPO=$(cd "$(dirname "$0")/../.." && pwd)
W=${DIRECT_WORK:-$HOME/direct-work}
out() { echo "$1=$2"; [ -z "${GITHUB_OUTPUT:-}" ] || echo "$1=$2" >> "$GITHUB_OUTPUT"; }
note() { echo "$*"; [ -z "${GITHUB_STEP_SUMMARY:-}" ] || echo "$*" >> "$GITHUB_STEP_SUMMARY"; }

# newest unexpired artifact of that name from this repository's own runs: "run_id branch", or nothing.
# With a second argument, a run on that branch is preferred.
artifact_run() {
  gh api "repos/${GITHUB_REPOSITORY}/actions/artifacts?name=$1&per_page=50" --jq '
    [.artifacts[] | select(.expired == false and .workflow_run.repository_id == .workflow_run.head_repository_id)
     | {run: .workflow_run.id, branch: .workflow_run.head_branch}] as $a
    | (($a | map(select(.branch == "'"${2:-}"'")) | .[0]) // $a[0]) | select(. != null) | "\(.run) \(.branch)"'
}

case "${1:?command}" in
  plan)
    branch=${GITHUB_REF_NAME:-}
    for kind in android desktop; do
      key=$("$REPO/tools/direct/engine/engine_key.sh" "$kind")
      name=direct-engine-android-arm64-$key; target=android-arm64
      [ "$kind" = desktop ] && { name=direct-engine-linux-x86_64-$key; target=linux-x86_64; }
      found=$(artifact_run "$name" | cut -d' ' -f1) || found=
      cache=$(artifact_run "direct-scons-cache-$target" "$branch") || cache=
      out "${kind}_key" "$key"; out "${kind}_run" "$found"; out "${kind}_cache_run" "${cache%% *}"
      if [ -n "$found" ]; then note "$kind engine $key: already built by run $found, not rebuilt"
      else note "$kind engine $key: not built yet; SCons cache from run ${cache:-none}"; fi
    done
    ;;
  resolve)
    wait_min=${2:-0}
    key=$("$REPO/tools/direct/engine/engine_key.sh" android)
    name=direct-engine-android-arm64-$key
    deadline=$(( $(date +%s) + wait_min * 60 ))
    while :; do
      found=$(artifact_run "$name" | cut -d' ' -f1) || found=
      [ -z "$found" ] || break
      [ "$(date +%s)" -lt "$deadline" ] || break
      echo "no artifact $name yet; waiting for a Direct engine build ($(( (deadline - $(date +%s)) / 60 )) min left)"
      sleep 30
    done
    out key "$key"; out run "$found"; out name "$name"
    if [ -z "$found" ]; then
      echo "::error::no Direct engine artifact $name. Push a change under tools/direct/engine, or dispatch 'Direct engine build' on this branch, then re-run."
      exit 1
    fi
    note "Direct engine $key from run $found"
    ;;
  cache-restore)
    target=${2:?target}; run=${3:-}
    mkdir -p "$W/scons-cache"
    if [ -z "$run" ]; then echo "no earlier SCons cache: a cold build"; exit 0; fi
    d=$(mktemp -d)
    if "$0" retry 3 gh run download "$run" -R "$GITHUB_REPOSITORY" -n "direct-scons-cache-$target" -D "$d"; then
      zstd -dc "$d/scons-cache-$target.tar.zst" | tar -xf - -C "$W/scons-cache"
      echo "SCons cache of run $run: $(find "$W/scons-cache" -type f | wc -l) entries, $(du -sm "$W/scons-cache" | cut -f1) MB"
    else
      echo "::warning::the SCons cache of run $run could not be fetched: a cold build"
    fi
    rm -rf "$d"
    # an entry this build reads gets a new access time (relatime: older than its change time); cache-pack keeps those
    find "$W/scons-cache" -type f -exec touch -a -d '2001-01-01' {} +
    touch "$W/scons-cache.restored"
    ;;
  cache-pack)
    target=${2:?target}
    [ -d "$W/scons-cache" ] || exit 0
    total=$(find "$W/scons-cache" -type f | wc -l)
    list=$(mktemp)
    ( cd "$W/scons-cache" && find . -type f -newerat '2001-01-02' > "$list" )
    used=$(wc -l < "$list")
    # a file system that does not record access times would make every entry look unused
    if [ "$used" -lt $(( total / 4 )) ]; then ( cd "$W/scons-cache" && find . -type f > "$list" ); echo "access times look unusable: keeping all $total entries"; fi
    tar -cf - -C "$W/scons-cache" -T "$list" | zstd -T0 -3 -q -o "${RUNNER_TEMP:-/tmp}/scons-cache-$target.tar.zst"
    echo "SCons cache: $used of $total entries used, packed $(du -m "${RUNNER_TEMP:-/tmp}/scons-cache-$target.tar.zst" | cut -f1) MB"
    ;;
  retry)
    n=${2:?attempts}; shift 2
    delay=15
    for i in $(seq 1 "$n"); do
      "$@" && exit 0
      rc=$?
      [ "$i" -lt "$n" ] || { echo "retry: '$1' failed $n times" >&2; exit "$rc"; }
      echo "retry: attempt $i of '$1' failed (exit $rc); again in $delay s" >&2
      sleep "$delay"; delay=$(( delay * 2 ))
    done
    ;;
  *) echo "direct-engine.sh: unknown command $1" >&2; exit 2 ;;
esac
