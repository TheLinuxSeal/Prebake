#!/usr/bin/env bash
# CRaC client test: the baked client with its JDK AOT cache, against a restore from a CRaC checkpoint taken inside
# Minecraft's constructor, once the first resource reload has prepared and before the GPU, the window and audio exist.
# Made for NixOS; the prototype targets Minecraft 26.4 (Fabric).
#
#   experiments/crac-client/run-test.sh <client-dir> <world> [runs-per-mode] [game args...]
#
# <client-dir> and <world> as for scripts/bench-client.sh: a 26.4 client from setup-test-client.sh with the bench
# mod, baked, and a world's folder name in <client-dir>/saves. Game args (e.g. --width 1920 --height 1080) go to every
# run; the restored runs get the checkpoint run's, because the game read its arguments before the checkpoint.
#
# The script starts itself in experiments/crac-client/shell.nix (the repo's shell.nix plus libstdc++ and Azul Zulu's
# CRaC JDK, built from zulu-crac.nix). Environment: JAVA (the JDK for prebake bake and the baked+aot runs, default:
# java on PATH), PREBAKE_JAR (default build/libs/prebake.jar), PREBAKE_BENCH_SETTLE and PREBAKE_BENCH_MEASURE (default
# 20 and 40 s), PREBAKE_BENCH_TIMEOUT (seconds per run, default 900), PREBAKE_CRAC_KEEP=1 (keep the prototype mod, the
# checkpoint and the caches afterwards).
#
# Meanwhile it changes <client-dir>: adds mods/prebake-crac-client-proto.jar and bakes with it, records two AOT caches
# (one per JDK), writes the checkpoint (about 600 MB) to prebake-crac/. At the end it removes them and bakes again
# without the mod. Results: <client-dir>/prebake-bench/crac-<time>/summary.txt (share that; the checkpoint holds the
# game's memory, launch arguments included, so keep it to yourself).
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)

if [ -z "${PREBAKE_CRAC_SHELL:-}" ]; then
  command -v nix-shell >/dev/null || { echo "nix-shell not found (on another system: set ZULU_CRAC_HOME to a CRaC JDK 25 and PREBAKE_CRAC_SHELL=1)" >&2; exit 1; }
  echo "[crac] entering $here/shell.nix (the first time, Nix downloads and patches Azul's CRaC JDK)"
  exec nix-shell "$here/shell.nix" --run "$(printf '%q ' "$here/run-test.sh" "$@")"
fi

[ $# -ge 2 ] || { sed -n '2,22p' "$0" >&2; exit 2; }
dir=$(cd "$1" && pwd)
world=$2
runs=${3:-3}
shift $(( $# >= 3 ? 3 : 2 ))
game_args=("$@")

fail() { echo "[crac] $*" >&2; exit 1; }
[[ $runs =~ ^[1-9][0-9]*$ ]] || fail "runs-per-mode must be a positive number, not $runs"
command -v jq >/dev/null || fail "jq is required"
zulu=${ZULU_CRAC_HOME:?ZULU_CRAC_HOME is not set}/bin/java
[ -x "$zulu" ] && [ -f "$ZULU_CRAC_HOME/lib/libwarp.so" ] || fail "$ZULU_CRAC_HOME is not a CRaC JDK with the Warp engine"
java=${JAVA:-$(command -v java || true)}
[ -n "$java" ] || fail "no java on PATH: set JAVA to a JDK 25's bin/java (the one you normally use for the client)"
"$java" -version 2>&1 | grep -q -E 'version "2[5-9]' || fail "$java is not JDK 25 or later"
prebake_jar=${PREBAKE_JAR:-$repo/build/libs/prebake.jar}
[ -f "$prebake_jar" ] || fail "no $prebake_jar: build it with ./gradlew jar"
[ -x "$dir/prebake/run-client.sh" ] || fail "no baked client in $dir/prebake: run prebake bake --client-dir $1 first"
[ -f "$dir/versions/26.4/26.4.jar" ] || fail "$dir is not a Minecraft 26.4 client: the prototype only knows 26.4"
compgen -G "$dir/mods/prebake-bench*.jar" >/dev/null || fail "the bench mod is not in $dir/mods: run ./gradlew benchMod -PclientDir=$1, then bake again"
[ -f "$dir/saves/$world/level.dat" ] || fail "no world folder '$world' in $dir/saves (use the folder name, not the name shown in game)"
# JAVA_OPTS reaches the JVM split at spaces.
[[ "$dir$here" != *" "* ]] || fail "paths with spaces are not supported: $dir, $here"

work=$dir/prebake-crac
image=$work/image
proto_jar=$dir/mods/prebake-crac-client-proto.jar
zulu_aot=$dir/prebake/client-zulu.aot
out=$dir/prebake-bench/crac-$(date -u +%Y%m%d-%H%M%S)
mkdir -p "$out/logs"
export PREBAKE_BENCH_WORLD=$world PREBAKE_BENCH_OUT=$out
echo "[crac] results in $out"
echo "[crac] JDK for baked+aot: $("$java" -version 2>&1 | sed -n 2p)"
echo "[crac] JDK for CRaC: $("$zulu" -version 2>&1 | sed -n 2p)"

baked_with_mod=0
bake() { # bake <log name>
  "$java" -jar "$prebake_jar" bake --client-dir "$dir" >"$out/logs/bake-$1.log" 2>&1
}
cleanup() {
  local status=$?
  if [ "${PREBAKE_CRAC_KEEP:-0}" = 1 ]; then
    echo "[crac] kept the prototype mod, $work and $zulu_aot (PREBAKE_CRAC_KEEP=1)"
    return
  fi
  rm -rf "$work" "$zulu_aot" "$zulu_aot.stamp" "$dir/prebake-crac-max-texture-size.txt"
  if [ -f "$proto_jar" ]; then
    rm -f "$proto_jar"
    if [ "$baked_with_mod" = 1 ]; then
      echo "[crac] baking again without the prototype mod"
      bake without-prototype || echo "[crac] that bake failed (see $out/logs/bake-without-prototype.log): run prebake bake --client-dir $dir" >&2
    fi
  fi
  exit "$status"
}
trap cleanup EXIT

# The prototype mod, compiled against this client's Minecraft and libraries.
echo "[crac] building the prototype mod"
classes=$work/classes
rm -rf "$work"
mkdir -p "$classes"
chmod 700 "$work"
cp "$here/mod/resources/"* "$classes/"
mapfile -t sources < <(find "$here/mod/src" -name '*.java')
class_path=$dir/versions/26.4/26.4.jar:$(find "$dir/libraries" -name '*.jar' | tr '\n' ':')
"$ZULU_CRAC_HOME/bin/javac" --release 25 -proc:none -nowarn -Xlint:none -cp "$class_path" -d "$classes" "${sources[@]}" \
  >"$out/logs/javac.log" 2>&1 || { cat "$out/logs/javac.log" >&2; fail "the prototype mod did not compile"; }
(cd "$classes" && "$ZULU_CRAC_HOME/bin/jar" cf "$proto_jar" .)
echo "[crac] baking with it (it reorders Minecraft's constructor: resource listeners before the GPU and the window)"
baked_with_mod=1
bake with-prototype || fail "bake failed, see $out/logs/bake-with-prototype.log"

# The launcher's default JVM options without -XX:+AlwaysPreTouch, which would touch the whole heap before the
# checkpoint and so save all of it in the image.
defaults=$(grep -o "else java_opts=(.*); fi$" "$dir/prebake/run-client.sh" | sed -E 's/^else java_opts=\((.*)\); fi$/\1/')
eval "default_opts=($defaults)"
crac_opts=()
for opt in ${default_opts[@]+"${default_opts[@]}"}; do [ "$opt" = -XX:+AlwaysPreTouch ] || crac_opts+=("$opt"); done

# run <label> <log name> <env...>: one launch of the baked client with the bench mod; fails unless it exits cleanly.
run() {
  local label=$1 log=$out/logs/$2.log status=0 start=$SECONDS line
  shift 2
  env PREBAKE_BENCH_LABEL="$label" "$@" timeout "${PREBAKE_BENCH_TIMEOUT:-900}" "$dir/prebake/run-client.sh" \
    ${game_args[@]+"${game_args[@]}"} >"$log" 2>&1 || status=$?
  line=$(grep -a -F "[$label] title screen" "$log" | tail -1 | sed -E 's/^.*(\[[^]]*\] title screen)/\1/; s/; results in .*//' || true)
  if [ "$status" -eq 0 ] && [ -n "$line" ]; then
    echo "[bench] $line ($(( SECONDS - start )) s)"
  else
    echo "[bench] $label run failed (exit $status, $(( SECONDS - start )) s); see $log" >&2
    return 1
  fi
}

# AOT caches, recorded in a launch each (the JDK writes the cache when the game exits): one by Azul's JDK with the
# options the checkpoint run uses, then the usual one for the baked+aot runs.
echo "[crac] recording an AOT cache with the CRaC JDK"
rm -f "$dir/prebake/client.aot" "$dir/prebake/client.aot.stamp"
if run aot-training-crac aot-training-crac JAVA="$zulu" PREBAKE_AOT=record JAVA_OPTS="${crac_opts[*]}" \
    && [ -s "$dir/prebake/client.aot" ]; then
  mv -f "$dir/prebake/client.aot" "$zulu_aot"
  rm -f "$dir/prebake/client.aot.stamp"
else
  echo "[crac] no AOT cache from the CRaC JDK: the checkpoint is taken without one" >&2
  rm -f "$zulu_aot"
fi
echo "[crac] recording the AOT cache for baked+aot"
run aot-training aot-training JAVA="$java" PREBAKE_AOT=record && [ -s "$dir/prebake/client.aot" ] \
  || fail "no AOT cache was written for baked+aot"

# The checkpoint. No display: nothing may connect to the display server before it. The bench mod reads its
# settings now (world, label crac, results folder), so every restore reports as crac into this run's results.
echo "[crac] taking the checkpoint"
checkpoint_opts=("${crac_opts[@]}" "-XX:CRaCCheckpointTo=$image" -Dprebake.crac=checkpoint-late
  "-Dprebake.crac.files=$image-files" "-Djdk.crac.resource-policies=$here/crac-policies.yaml"
  --add-opens jdk.zipfs/jdk.nio.zipfs=ALL-UNNAMED)
[ -f "$zulu_aot" ] && checkpoint_opts+=("-XX:AOTCache=$zulu_aot")
status=0
# (The braces keep bash's "Killed" notice off the terminal: the JVM ends itself with SIGKILL after saving.)
{ env -u DISPLAY -u WAYLAND_DISPLAY PREBAKE_BENCH_LABEL=crac JAVA="$zulu" PREBAKE_AOT=off JAVA_OPTS="${checkpoint_opts[*]}" \
  timeout 300 "$dir/prebake/run-client.sh" ${game_args[@]+"${game_args[@]}"} >"$out/logs/checkpoint.log" 2>&1 || status=$?; } 2>/dev/null
if [ "$status" -ne 137 ] || ! grep -a -q 'checkpoint at' "$out/logs/checkpoint.log" || [ -z "$(ls -A "$image" 2>/dev/null)" ]; then
  grep -a -E '\[prebake-crac\]' "$out/logs/checkpoint.log" | tail -25 >&2 || true
  fail "the checkpoint failed (exit $status); see $out/logs/checkpoint.log"
fi
grep -a -E '\[prebake-crac\] (\+|checkpoint at)' "$out/logs/checkpoint.log" | sed 's/^.*\[prebake-crac\] /  /' >"$out/checkpoint-timeline.txt" || true
echo "[crac] checkpoint: $(du -sh "$image" | cut -f1), $(grep -a -o 'checkpoint at [0-9]* ms' "$out/logs/checkpoint.log" | head -1) after the JVM started"

# restore <log name>: one restored launch. The bench mod measured from the process start, which a restored JVM
# still reports as the checkpoint run's: its times are moved to this launch, and the marks from before the
# checkpoint (mods start, client init) are dropped.
restore() {
  local log=$out/logs/$1.log status=0 start=$SECONDS launch bench_start
  if [ -f "$image-files/files.tsv" ]; then # temporary files the process had mapped, put back where they were
    while IFS=$'\t' read -r copy path; do cmp -s "$image-files/$copy" "$path" || cp -p "$image-files/$copy" "$path"; done <"$image-files/files.tsv"
  fi
  launch=$(date +%s%3N)
  # Sodium sets __GL_THREADED_OPTIMIZATIONS=0 for NVIDIA's driver while the mods start, before the checkpoint; a
  # restored process has the environment of its own launch, so it is set here.
  (cd "$dir" && env __GL_THREADED_OPTIMIZATIONS=0 timeout "${PREBAKE_BENCH_TIMEOUT:-900}" "$zulu" "-XX:CRaCRestoreFrom=$image") \
    >"$log" 2>&1 || status=$?
  bench_start=$(grep -a -o 'bench-start-ms=[0-9]*' "$log" | head -1 | cut -d= -f2 || true)
  if [ "$status" -ne 0 ] || [ -z "$bench_start" ] || ! tail -n 1 "$out/results.jsonl" 2>/dev/null | jq -e '.label == "crac"' >/dev/null; then
    echo "[bench] crac run failed (exit $status, $(( SECONDS - start )) s); see $log" >&2
    return 1
  fi
  local fixed=$out/results.jsonl.tmp
  head -n -1 "$out/results.jsonl" >"$fixed"
  tail -n 1 "$out/results.jsonl" | jq -c --argjson delta "$(( bench_start - launch ))" '
    def moved: if . == null then null else ((. * 1000 + $delta) | round) / 1000 end;
    .startup_s |= (.pre_launch = null | .client_init = null | .first_frame |= moved | .title_screen |= moved)
    | .restored = true' >>"$fixed"
  mv -f "$fixed" "$out/results.jsonl"
  tail -n 1 "$out/results.jsonl" | jq -r --arg t "$(( SECONDS - start ))" \
    '"[bench] [crac] title screen \(.startup_s.title_screen) s from this launch, world join \(.world_join_s * 100 | round / 100) s, steady \(.steady.avg_fps | round) avg FPS (\($t) s)"'
  [ -f "$out/restore-timeline.txt" ] || grep -a -E '\[prebake-crac\] \+' "$log" | grep -v -E 'prepared: |status: ' \
    | sed 's/^.*\[prebake-crac\] /  /; /TitleScreen/q' >"$out/restore-timeline.txt" || true
}

modes=(baked+aot crac)
for (( round = 1; round <= runs; round++ )); do
  echo "[crac] round $round of $runs"
  for (( i = 0; i < ${#modes[@]}; i++ )); do
    mode=${modes[$(( (i + round - 1) % ${#modes[@]} ))]}
    case $mode in
      baked+aot) run baked+aot "baked+aot-$round" JAVA="$java" PREBAKE_AOT=use || true ;;
      crac) restore "crac-$round" || true ;;
    esac
  done
done

echo
[ -f "$out/results.jsonl" ] || fail "no results were written"
PREBAKE_BENCH_MODES="baked+aot crac" "$repo/scripts/bench-client.sh" --summary "$out" | tee "$out/summary.txt"
{
  echo
  echo "crac: checkpoint $(du -sh "$image" | cut -f1); timeline of the checkpoint run (ms after the JVM started):"
  cat "$out/checkpoint-timeline.txt" 2>/dev/null || true
  echo "timeline of the first restore (ms after the restore):"
  cat "$out/restore-timeline.txt" 2>/dev/null || true
} >>"$out/summary.txt"
echo
echo "[crac] summary and timelines: $out/summary.txt"
