#!/usr/bin/env bash
# Lanner Direct, mono-init: tests of the pre-init assembly (tools/direct/mono-init/preinit), run under CoreCLR and under
# a desktop Mono of the 9.0 line. No game files are needed: the hazard is reproduced by synthetic/ (our own code).
#
#   tools/direct/mono-init/run_tests.sh OUT [GAME_DATA_DIR]
#
# OUT            a scratch folder outside the repository (builds, logs, fingerprints).
# GAME_DATA_DIR  LOCAL ONLY, optional: the folder of an installed copy that holds sts2.dll (for example
#                "<Steam library>/steamapps/common/Slay the Spire 2/data_sts2_linuxbsd_x86_64"). The game's assemblies
#                are loaded in place and never copied; what is derived from them (fingerprints, scan) stays in OUT.
# DOTNET         the .NET 9 SDK's `dotnet` (default: dotnet on PATH).
# MONO_FW        a folder with a desktop Mono runtime (libcoreclr.so built from Mono, its System.Private.CoreLib.dll and
#                the framework assemblies). Default: the linux-x64 Mono runtime pack 9.0.0-preview.7 from NuGet.
# ENGINE, KIT    LOCAL ONLY, optional, with GAME_DATA_DIR: a Direct desktop engine binary and a Mono kit; then
#                run_engine_probe.sh also runs the game's own initialisation inside the engine.
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
OUT=$(realpath -m "${1:?usage: run_tests.sh OUT [GAME_DATA_DIR]}")
GAME_DATA=${2:-}
case $OUT in "$(cd "$HERE/../../.." && pwd)"/*) echo "OUT must be outside the repository" >&2; exit 2;; esac
DOTNET=${DOTNET:-dotnet}
export DOTNET_CLI_TELEMETRY_OPTOUT=1 DOTNET_NOLOGO=1
mkdir -p "$OUT/logs" "$OUT/src"

# ---- build (from a copy, so the tree gets no bin/obj) ----
command rm -rf "$OUT/src" "$OUT/harness" "$OUT/synthetic"; mkdir -p "$OUT/src"
command cp -r "$HERE/preinit" "$HERE/harness" "$HERE/synthetic" "$HERE/monopack" "$HERE/inputfeel" "$OUT/src/"
build() { ( cd "$OUT/src/$1" && "$DOTNET" build "$2" -c Release -o "$OUT/$1" -v q > "$OUT/logs/build-$1.log" 2>&1 ) || { tail -20 "$OUT/logs/build-$1.log"; exit 1; }; }
build harness Harness.csproj
build synthetic Synthetic.csproj
build inputfeel Lanner.Direct.InputFeel.csproj
( cd "$OUT/src/inputfeel/sim" && "$DOTNET" build Sim.csproj -c Release -o "$OUT/inputfeel-sim" -v q > "$OUT/logs/build-inputfeel-sim.log" 2>&1 ) || { tail -20 "$OUT/logs/build-inputfeel-sim.log"; exit 1; }
FEEL=$OUT/inputfeel/Lanner.Direct.InputFeel.dll
test -f "$FEEL"
command cp -f "$FEEL" "$OUT/harness/"     # next to the harness, so Mono finds it by simple name as it does in a launch folder
PREINIT=$OUT/harness/Lanner.Direct.PreInit.dll
test -f "$PREINIT"
cc -O1 -Wall -o "$OUT/host" "$HERE/host.c" -ldl

# ---- the Mono runtime ----
if [ -z "${MONO_FW:-}" ]; then
  ( cd "$OUT/src/monopack" && "$DOTNET" restore MonoPack.csproj --packages "$OUT/nuget" > "$OUT/logs/monopack.log" 2>&1 ) || { tail -20 "$OUT/logs/monopack.log"; exit 1; }
  RT=$(ls -d "$OUT"/nuget/microsoft.netcore.app.runtime.mono.linux-x64/*/runtimes/linux-x64 | head -1)
  MONO_FW=$OUT/fw-mono; command rm -rf "$MONO_FW"; mkdir -p "$MONO_FW"
  for f in "$RT"/lib/net9.0/*.dll "$RT"/native/System.Private.CoreLib.dll "$RT"/native/*.so; do command cp -f "$f" "$MONO_FW/"; done
fi
test -f "$MONO_FW/libcoreclr.so"

fails=0
SPEC='Synthetic|Synthetic.Registry|Synthetic.Db'
# run NAME coreclr|mono hook|nohook [K=V ...] -- harness args      -> $OUT/logs/NAME.log
run() {
  local name=$1 rt=$2 hook=$3; shift 3
  local envs=()
  while [ "$1" != "--" ]; do envs+=("$1"); shift; done; shift
  if [ "$rt" = coreclr ]; then
    [ "$hook" = hook ] && envs+=("DOTNET_STARTUP_HOOKS=$PREINIT")
    env "${envs[@]}" "$DOTNET" "$OUT/harness/MonoInitHarness.dll" "$@" > "$OUT/logs/$name.log" 2>&1 || true
  else
    [ "$hook" = hook ] && envs+=("HOST_PROPS=STARTUP_HOOKS=Lanner.Direct.PreInit")   # by simple name, as Direct does
    env "${envs[@]}" "$OUT/host" "$MONO_FW/libcoreclr.so" "$MONO_FW" "$OUT/harness/MonoInitHarness.dll" "$@" > "$OUT/logs/$name.log" 2>&1 || true
  fi
}
has() { grep -q -- "$2" "$OUT/logs/$1.log" || { echo "FAIL $1: expected: $2"; fails=$((fails + 1)); }; }
hasnot() { ! grep -q -- "$2" "$OUT/logs/$1.log" || { echo "FAIL $1: not expected: $2"; fails=$((fails + 1)); }; }
same() { cmp -s "$1" "$2" || { echo "FAIL: $1 and $2 differ"; fails=$((fails + 1)); }; }
S="--dir $OUT/synthetic"
INIT='call:Synthetic|Synthetic.Db|Init'
USE='call:Synthetic|Synthetic.Later|UseStatics'
fp() { echo "fingerprint:Synthetic|Synthetic.Db|$OUT/fp-$1.txt"; }
ord() { echo "order:Synthetic|Synthetic.Registry|$OUT/order-$1.txt"; }
command rm -f "$OUT"/fp-*.txt "$OUT"/order-*.txt 2>/dev/null || true

echo "== runtimes"
run s-coreclr-plain coreclr nohook -- $S "$INIT" "$USE" "$(fp coreclr-plain)" "$(ord coreclr-plain)"
run s-mono-plain mono nohook -- $S "flags:Synthetic|Synthetic.BlitzRun" "$INIT"
grep -h "harness: runtime" "$OUT/logs/s-coreclr-plain.log" "$OUT/logs/s-mono-plain.log"
has s-coreclr-plain "harness: runtime CoreCLR"
has s-mono-plain "harness: runtime Mono"

echo "== 1. the hazard: fine on CoreCLR, throws on Mono"
has s-coreclr-plain "harness: done, 0 step(s) threw"
has s-mono-plain "beforefieldinit=True cctor=True"
has s-mono-plain "step $INIT: THREW .*TypeInitializationException: The type initializer for 'Synthetic.BlitzRun' threw an exception. ---> System.Collections.Generic.KeyNotFoundException: The given key 'CHARM.SHARP' was not present"

echo "== 2. confirmation by reversal: CoreCLR throws the same once the static constructor is forced early"
run s-coreclr-early coreclr nohook -- $S "cctor:Synthetic|Synthetic.BlitzRun"
has s-coreclr-early "THREW System.TypeInitializationException: .*'Synthetic.BlitzRun'.*KeyNotFoundException: The given key 'CHARM.SHARP'"
run s-mono-first mono nohook -- $S "init-first:Synthetic|Synthetic.Registry|Synthetic.Db|Init|Sharp,Swift,Ant,Zap" "$USE"
has s-mono-first "harness: done, 0 step(s) threw"

echo "== 3. the fix on Mono: startup hook by name, the game's own Init then works, the statics hold the database's objects"
run s-mono-fixed mono hook "DROIDDECK_DIRECT_PREINIT_SPEC=$SPEC" -- $S "$INIT" "$USE" "$(fp mono-fixed)" "$(ord mono-fixed)"
has s-mono-fixed "direct-preinit: Mono: waiting for Synthetic"
has s-mono-fixed "direct-preinit: Synthetic: 13 model types in 5 categories; 3 have a static constructor that reads Db (BlitzRun, AntFight, Maker)"
has s-mono-fixed "direct-preinit: Synthetic: category order: RunKind after Charm; Fight after Beast"
has s-mono-fixed "direct-preinit: Synthetic: order inside category Beast changed"
has s-mono-fixed "direct-preinit: Synthetic: model list reordered for Mono"
has s-mono-fixed "harness: done, 0 step(s) threw"
printf 'Synthetic.%s\n' Plain Sharp Swift BlitzRun StandardRun Ant Yak Zap Maker AntFight QuietFight IceOrb SparkOrb > "$OUT/order-expected.txt"
same "$OUT/order-expected.txt" "$OUT/order-mono-fixed.txt"

echo "== 4. nothing on CoreCLR: the hook returns at once, the list is untouched"
run s-coreclr-hook coreclr hook "DROIDDECK_DIRECT_PREINIT_SPEC=$SPEC" -- $S "$INIT" "$USE" "$(fp coreclr-hook)" "$(ord coreclr-hook)"
has s-coreclr-hook "direct-preinit: CoreCLR: nothing to do"
hasnot s-coreclr-hook "reordered"
has s-coreclr-hook "harness: done, 0 step(s) threw"
same "$OUT/order-coreclr-plain.txt" "$OUT/order-coreclr-hook.txt"
same "$OUT/fp-coreclr-plain.txt" "$OUT/fp-coreclr-hook.txt"

echo "== 5. what the reorder changes: only the whole-list sequences, and Beast (a beast asks for a later beast)"
python3 "$HERE/compare_fingerprints.py" "$OUT/fp-coreclr-plain.txt" "$OUT/fp-mono-fixed.txt" \
  --allow-order All --allow-order AllSubtypes --allow-order _byId --allow-order AllBeasts > "$OUT/logs/compare-synthetic.log" || { echo "FAIL fingerprints"; fails=$((fails + 1)); }
cat "$OUT/logs/compare-synthetic.log"
grep -q "allowed: property AllBeasts" "$OUT/logs/compare-synthetic.log" || { echo "FAIL: AllBeasts was expected to change"; fails=$((fails + 1)); }
# forced on CoreCLR, the same reorder gives the same list as on Mono
run s-coreclr-forced coreclr hook "DROIDDECK_DIRECT_PREINIT_SPEC=$SPEC" DROIDDECK_DIRECT_PREINIT=force -- $S "$INIT" "$USE" "$(fp coreclr-forced)" "$(ord coreclr-forced)"
has s-coreclr-forced "direct-preinit: forced on CoreCLR"
same "$OUT/order-mono-fixed.txt" "$OUT/order-coreclr-forced.txt"
same "$OUT/fp-mono-fixed.txt" "$OUT/fp-coreclr-forced.txt"

echo "== 6. switches: 0 turns it off, dry only reports"
command rm -f "$OUT/logs/s-mono-dry.preinit.txt"
run s-mono-off mono hook "DROIDDECK_DIRECT_PREINIT_SPEC=$SPEC" DROIDDECK_DIRECT_PREINIT=0 -- $S "$INIT"
has s-mono-off "direct-preinit: disabled by DROIDDECK_DIRECT_PREINIT=0"
has s-mono-off "THREW .*'Synthetic.BlitzRun'"
run s-mono-nohookprop mono nohook "HOST_PROPS=STARTUP_HOOKS=" -- $S "$INIT"     # what the host composes for =0: an empty list, nothing loaded
hasnot s-mono-nohookprop "direct-preinit"
has s-mono-nohookprop "THREW .*'Synthetic.BlitzRun'"
run s-mono-dry mono hook "DROIDDECK_DIRECT_PREINIT_SPEC=$SPEC" DROIDDECK_DIRECT_PREINIT=dry "DROIDDECK_DIRECT_PREINIT_LOG=$OUT/logs/s-mono-dry.preinit.txt" -- $S "$INIT"
has s-mono-dry "direct-preinit: Synthetic: dry run, the list is left as it was"
has s-mono-dry "THREW .*'Synthetic.BlitzRun'"
grep -q "dry run" "$OUT/logs/s-mono-dry.preinit.txt" || { echo "FAIL: DROIDDECK_DIRECT_PREINIT_LOG file"; fails=$((fails + 1)); }

echo "== 7. a game that changed: names that are gone are logged and nothing else happens"
run s-mono-gone mono hook 'DROIDDECK_DIRECT_PREINIT_SPEC=Synthetic|Synthetic.NoSuchRegistry|Synthetic.Db' -- $S "$INIT"
has s-mono-gone "direct-preinit: Synthetic: Synthetic.NoSuchRegistry is not there (the game changed?); nothing done"
has s-mono-gone "harness: done, 1 step(s) threw"
run s-mono-default mono hook -- $S "$INIT"          # built-in target (sts2) never loads here: the hook just waits
has s-mono-default "direct-preinit: Mono: waiting for sts2"
has s-mono-default "harness: done, 1 step(s) threw"
run s-mono-already mono hook "DROIDDECK_DIRECT_PREINIT_SPEC=$SPEC" -- $S "init-first:Synthetic|Synthetic.Registry|Synthetic.Db|Init|" "$(ord mono-already)"
has s-mono-already "harness: done, 0 step(s) threw"

echo "== 8. the plan, as the harness prints it"
run s-plan coreclr nohook -- $S "plan:Synthetic|Synthetic.Registry|Synthetic.Db"
has s-plan "eager RunKind Synthetic.BlitzRun needs Charm:Sharp,Charm:Swift$"
has s-plan "eager Fight Synthetic.AntFight needs Beast:Ant$"
has s-plan "eager Beast Synthetic.Maker needs Beast:Zap$"
hasnot s-plan "eager Orb"
hasnot s-plan "unknown"

echo "== 9. the input buffer (docs/direct/input-3.md): its rules against the model of the game's gates, and the hook's switch"
SIM_RUNS=${SIM_RUNS:-20000}
"$DOTNET" "$OUT/inputfeel-sim/InputFeelSim.dll" "$SIM_RUNS" 1 > "$OUT/logs/f-sim-coreclr.log" 2>&1 || true
"$OUT/host" "$MONO_FW/libcoreclr.so" "$MONO_FW" "$OUT/inputfeel-sim/InputFeelSim.dll" 3000 5 > "$OUT/logs/f-sim-mono.log" 2>&1 || true
grep -h "inputfeel-sim:" "$OUT/logs/f-sim-coreclr.log" | cut -c1-240
grep -h "inputfeel-sim: \(runs with\|PASS\|FAIL\)" "$OUT/logs/f-sim-mono.log" | sed 's/^/mono: /'
has f-sim-coreclr "inputfeel-sim: $SIM_RUNS bursts"
has f-sim-coreclr "inputfeel-sim: runs with a violated rule (buffer on): 0$"
has f-sim-coreclr "inputfeel-sim: PASS"
hasnot f-sim-coreclr "VIOLATION"
has f-sim-mono "inputfeel-sim: 3000 bursts"
has f-sim-mono "inputfeel-sim: PASS"
# the shipping assembly as a startup hook: silent and idle unless its switch is 1; with it, it waits for the game and nothing else
run f-mono-off mono nohook "HOST_PROPS=STARTUP_HOOKS=Lanner.Direct.PreInit:Lanner.Direct.InputFeel" "DROIDDECK_DIRECT_PREINIT_SPEC=$SPEC" -- $S "$INIT" "$USE"
hasnot f-mono-off "direct-inputfeel"
has f-mono-off "direct-preinit: Synthetic: model list reordered for Mono"
has f-mono-off "harness: done, 0 step(s) threw"
run f-mono-on mono nohook "HOST_PROPS=STARTUP_HOOKS=Lanner.Direct.PreInit:Lanner.Direct.InputFeel" "DROIDDECK_DIRECT_PREINIT_SPEC=$SPEC" DROIDDECK_DIRECT_INPUT_BUFFER=1 -- $S "$INIT" "$USE"
has f-mono-on "direct-inputfeel: on: waiting for the game's assembly"
has f-mono-on "direct-preinit: Synthetic: model list reordered for Mono"
has f-mono-on "harness: done, 0 step(s) threw"
run f-coreclr-on coreclr nohook "DOTNET_STARTUP_HOOKS=$FEEL" DROIDDECK_DIRECT_INPUT_BUFFER=1 -- $S "$INIT" "$USE"
has f-coreclr-on "direct-inputfeel: on: waiting for the game's assembly"
has f-coreclr-on "harness: done, 0 step(s) threw"

if [ -n "$GAME_DATA" ]; then
  echo "== LOCAL ONLY: the owner's copy in $GAME_DATA"
  test -f "$GAME_DATA/sts2.dll"
  sha256sum "$GAME_DATA/sts2.dll" | cut -c1-64
  M=MegaCrit.Sts2.Core.Models; R="sts2|$M.AbstractModelSubtypes|$M.ModelDb"; G=(--dir "$GAME_DATA")
  GINIT="init-first:$R|Init|"      # the database's Init with the generated list (what the game passes when no mods are loaded)
  run g-coreclr-plain coreclr nohook -- "${G[@]}" "flags:sts2|$M.Blitz.BlitzRunModel" "$GINIT" "prime:$R|_allAbstractModelSubtypes" "fingerprint:sts2|$M.ModelDb|$OUT/fp-g-coreclr-plain.txt" "scan:$R|$OUT/scan.tsv"
  has g-coreclr-plain "BlitzRunModel: beforefieldinit=True cctor=True"
  has g-coreclr-plain "harness: done, 0 step(s) threw"
  run g-mono-plain mono nohook -- "${G[@]}" "$GINIT"
  has g-mono-plain "THREW .*TypeInitializationException: The type initializer for 'MegaCrit.Sts2.Core.Models.Blitz.BlitzRunModel' threw an exception. ---> System.Collections.Generic.KeyNotFoundException: The given key 'ENCHANTMENT.SHARP' was not present in the dictionary."
  run g-coreclr-early coreclr nohook -- "${G[@]}" "new:sts2|$M.Blitz.BlitzRunModel" "cctor:sts2|$M.Blitz.BlitzRunModel"
  has g-coreclr-early "step new:sts2|$M.Blitz.BlitzRunModel: ok"
  has g-coreclr-early "step cctor:sts2|$M.Blitz.BlitzRunModel: THREW .*KeyNotFoundException: The given key 'ENCHANTMENT.SHARP'"
  run g-mono-new mono nohook -- "${G[@]}" "new:sts2|$M.Blitz.BlitzRunModel"
  has g-mono-new "step new:sts2|$M.Blitz.BlitzRunModel: THREW .*KeyNotFoundException: The given key 'ENCHANTMENT.SHARP'"
  # the reorder, forced on CoreCLR (outside the engine Mono cannot finish Init: its eager static constructors reach
  # the engine's native functions, which are not there): every derived collection must come out as without it
  run g-coreclr-forced coreclr hook DROIDDECK_DIRECT_PREINIT=force -- "${G[@]}" "$GINIT" "prime:$R|_allAbstractModelSubtypes" "fingerprint:sts2|$M.ModelDb|$OUT/fp-g-coreclr-forced.txt" "order:sts2|$M.AbstractModelSubtypes|$OUT/order-g-coreclr-forced.txt"
  has g-coreclr-forced "direct-preinit: sts2: model list reordered for Mono"
  has g-coreclr-forced "harness: done, 0 step(s) threw"
  python3 "$HERE/compare_fingerprints.py" "$OUT/fp-g-coreclr-plain.txt" "$OUT/fp-g-coreclr-forced.txt" \
    --allow-order All --allow-order AllAbstractModelSubtypes --allow-order _contentById || { echo "FAIL game fingerprints"; fails=$((fails + 1)); }
  # on Mono the hook (default target, by name) computes the same order
  run g-mono-hook mono hook -- "${G[@]}" "order:sts2|$M.AbstractModelSubtypes|$OUT/order-g-mono-hook.txt"
  has g-mono-hook "direct-preinit: sts2: model list reordered for Mono"
  grep -h "direct-preinit: sts2" "$OUT/logs/g-mono-hook.log" | cut -c1-400
  same "$OUT/order-g-coreclr-forced.txt" "$OUT/order-g-mono-hook.txt"
  if [ -n "${ENGINE:-}" ] && [ -n "${KIT:-}" ]; then
    echo "== LOCAL ONLY: the game's own initialisation inside the Direct desktop engine on Mono"
    GAME=$(dirname "$GAME_DATA") DOTNET="$DOTNET" "$HERE/run_engine_probe.sh" "$OUT/engine" off DROIDDECK_DIRECT_PREINIT=0 > "$OUT/logs/engine-off.log" 2>&1 || true
    has engine-off "ExecuteEssential: THREW .*BlitzRunModel.*KeyNotFoundException: The given key 'ENCHANTMENT.SHARP'"
    GAME=$(dirname "$GAME_DATA") DOTNET="$DOTNET" "$HERE/run_engine_probe.sh" "$OUT/engine" on > "$OUT/logs/engine-on.log" 2>&1 || { echo "FAIL engine probe with the fix"; fails=$((fails + 1)); }
    has engine-on "direct-preinit: sts2: model list reordered for Mono"
    has engine-on "monoinit-probe: done, 0 step(s) threw"
    grep -h "monoinit-probe: " "$OUT/logs/engine-off.log" "$OUT/logs/engine-on.log" | cut -c1-240
    python3 "$HERE/compare_fingerprints.py" "$OUT/fp-g-coreclr-plain.txt" "$OUT/engine/fingerprint-on.txt" \
      --allow-order All --allow-order AllAbstractModelSubtypes --allow-order _contentById || { echo "FAIL engine fingerprint"; fails=$((fails + 1)); }
  fi
fi
echo "run_tests: $fails failure(s); logs in $OUT/logs"
[ "$fails" = 0 ]
