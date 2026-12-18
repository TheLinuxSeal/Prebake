#!/usr/bin/env bash
# CRaC test for a NeoForge 1.21.1 client: Prebake's baked launch with its class data archive, against a restore from a
# CRaC checkpoint taken in Minecraft's constructor once the mods are loaded, before the window exists. Made for NixOS.
#
#   experiments/crac-neoforge/run-test.sh <client-dir> [runs-per-mode] [game args...]
#
# <client-dir>: a NeoForge 21.1 client in the Minecraft launcher's layout, from scripts/setup-neoforge.sh (not a Prism
# instance). The pack measured with this prototype:
#   scripts/setup-neoforge.sh client run/client-neoforge scripts/packs/aeronautics-neoforge.txt 21.1.268
# Every run is timed from launch to the title screen and stopped there. Game args (e.g. --width 1920 --height 1080) go
# to every run; the restored runs get the checkpoint run's, because the game read them before the checkpoint.
#
# The script starts itself in experiments/crac-client/shell.nix (the repo's shell.nix plus libstdc++ and Azul Zulu's
# CRaC JDK). Environment: JAVA (JDK 25 for the bake and the baked runs, default: java on PATH), PREBAKE_JAR (default
# build/libs/prebake.jar), PREBAKE_CRAC_HEAP (-Xmx, default 6G), PREBAKE_CRAC_TIMEOUT (seconds a run may take to reach
# the title screen, default 600), PREBAKE_CRAC_LINGER (seconds each run stays open at the title screen before it is
# stopped, to look at it; default 0, the times are the same), PREBAKE_CRAC_KEEP=1 (keep the prototype mod and the
# checkpoint afterwards).
#
# Meanwhile it changes <client-dir>: adds mods/prebake-crac-neo.jar and bakes with it into .prebake (replacing the bake
# there), records Prebake's class data archive, and turns FML's early window off in config/fml.toml for the checkpoint
# run only. The checkpoint (about 1.5 GB for that pack) goes to prebake-crac/. At the end it removes the mod and the
# checkpoint, puts fml.toml back and bakes again without the mod. Results:
# <client-dir>/prebake-bench/crac-neoforge-<time>/summary.txt (share that; the checkpoint holds the game's memory).
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)

if [ -z "${PREBAKE_CRAC_SHELL:-}" ]; then
  command -v nix-shell >/dev/null || { echo "nix-shell not found (on another system: set ZULU_CRAC_HOME to a CRaC JDK 25 and PREBAKE_CRAC_SHELL=1)" >&2; exit 1; }
  echo "[crac] entering $repo/experiments/crac-client/shell.nix (the first time, Nix downloads and patches Azul's CRaC JDK)"
  exec nix-shell "$repo/experiments/crac-client/shell.nix" --run "$(printf '%q ' "$here/run-test.sh" "$@")"
fi

[ $# -ge 1 ] || { sed -n '2,22p' "$0" >&2; exit 2; }
dir=$(cd "$1" && pwd)
runs=${2:-3}
shift $(( $# >= 2 ? 2 : 1 ))
game_extra=("$@")

fail() { echo "[crac] $*" >&2; exit 1; }
[[ $runs =~ ^[1-9][0-9]*$ ]] || fail "runs-per-mode must be a positive number, not $runs"
zulu=${ZULU_CRAC_HOME:?ZULU_CRAC_HOME is not set}/bin/java
[ -x "$zulu" ] && [ -f "$ZULU_CRAC_HOME/lib/libwarp.so" ] || fail "$ZULU_CRAC_HOME is not a CRaC JDK with the Warp engine"
java=${JAVA:-$(command -v java || true)}
[ -n "$java" ] || fail "no java on PATH: set JAVA to a JDK 25's bin/java (the one you normally use for the client)"
"$java" -version 2>&1 | grep -q -E 'version "2[5-9]' || fail "$java is not JDK 25 or later"
prebake_jar=${PREBAKE_JAR:-$repo/build/libs/prebake.jar}
[ -f "$prebake_jar" ] || fail "no $prebake_jar: build it with ./gradlew jar"
heap=${PREBAKE_CRAC_HEAP:-6G}
limit=${PREBAKE_CRAC_TIMEOUT:-600}
linger=${PREBAKE_CRAC_LINGER:-0}
[[ $linger =~ ^[0-9]+$ ]] || fail "PREBAKE_CRAC_LINGER must be a number of seconds, not $linger"
mapfile -t versions < <(cd "$dir/versions" 2>/dev/null && ls -d neoforge-21.1.* 2>/dev/null)
[ ${#versions[@]} -eq 1 ] || fail "expected one NeoForge 21.1 version in $dir/versions (from scripts/setup-neoforge.sh client), found ${#versions[@]}"
version=${versions[0]}
neoforge=${version#neoforge-}
[ -d "$dir/mods" ] || fail "no mods folder in $dir"
sodium=$(compgen -G "$dir/mods/sodium*.jar" || true)
[[ "$dir$here" != *" "* ]] || fail "paths with spaces are not supported: $dir, $here"

work=$dir/prebake-crac
image=$work/image
proto_jar=$dir/mods/prebake-crac-neo.jar
fml=$dir/config/fml.toml
fml_saved=$work/fml.toml.orig
archive=$dir/.prebake/client.jsa
out=$dir/prebake-bench/crac-neoforge-$(date -u +%Y%m%d-%H%M%S)
mkdir -p "$out/logs"
echo "[crac] results in $out"
echo "[crac] NeoForge $neoforge, $(ls "$dir/mods" | grep -c '\.jar$') mod jars"
echo "[crac] JDK for the baked runs: $("$java" -version 2>&1 | sed -n 2p)"
echo "[crac] JDK for CRaC: $("$zulu" -version 2>&1 | sed -n 2p)"

baked_with_mod=0
bake() { # bake <log name>
  (cd "$dir" && "$java" "-Xmx$heap" "-javaagent:$prebake_jar=bake" "@$work/jvm.args" "@$work/game.args") \
    >"$out/logs/bake-$1.log" 2>&1
}
put_back_fml() {
  if [ -f "$fml_saved" ] && ! cmp -s "$fml_saved" "$fml"; then cp -p "$fml_saved" "$fml"; fi
}
cleanup() {
  local status=$?
  put_back_fml
  if [ "${PREBAKE_CRAC_KEEP:-0}" = 1 ]; then
    echo "[crac] kept the prototype mod and $work (PREBAKE_CRAC_KEEP=1)"
    exit "$status"
  fi
  if [ -f "$image-files/files.tsv" ]; then # temporary libraries the checkpoint run extracted and nobody deleted
    while IFS=$'\t' read -r copy path; do rm -f "$path"; done <"$image-files/files.tsv"
  fi
  if [ -f "$proto_jar" ]; then
    rm -f "$proto_jar"
    if [ "$baked_with_mod" = 1 ]; then
      echo "[crac] baking again without the prototype mod"
      rm -f "$archive"
      bake without-prototype || echo "[crac] that bake failed (see $out/logs/bake-without-prototype.log); launching with Prebake bakes again" >&2
    fi
  fi
  rm -rf "$work"
  exit "$status"
}
trap cleanup EXIT

rm -rf "$work"
mkdir -p "$work/classes"
chmod 700 "$work"

echo "[crac] reading the client's launch arguments"
"$java" -cp "$prebake_jar" "$here/LaunchArgs.java" "$dir" "$version" "$work" >"$out/logs/launch-args.log" 2>&1 \
  || { cat "$out/logs/launch-args.log" >&2; fail "could not read the launch of $version"; }

# The prototype mod, compiled against this client's Minecraft (NeoForge's patched classes first) and libraries.
echo "[crac] building the prototype mod"
patched=$(find "$dir/libraries/net/neoforged/neoforge/$neoforge" -name "neoforge-$neoforge-client.jar" | head -1)
[ -n "$patched" ] || fail "no neoforge-$neoforge-client.jar in $dir/libraries"
cp -r "$here/mod/resources/." "$work/classes/"
mapfile -t sources < <(find "$here/mod/src" -name '*.java')
class_path=$patched:$(find "$dir/libraries" -name '*.jar' ! -name '*installer*' | tr '\n' ':')
"$ZULU_CRAC_HOME/bin/javac" --release 21 -proc:none -nowarn -Xlint:none -cp "$class_path" -d "$work/classes" "${sources[@]}" \
  >"$out/logs/javac.log" 2>&1 || { cat "$out/logs/javac.log" >&2; fail "the prototype mod did not compile"; }
(cd "$work/classes" && "$ZULU_CRAC_HOME/bin/jar" cf "$proto_jar" .)

echo "[crac] baking with it (it moves mod loading in front of the game window)"
baked_with_mod=1
bake with-prototype || fail "the bake failed, see $out/logs/bake-with-prototype.log"
# The plugin's notes: the constructor move, and the window's OpenGL version hints.
notes=$(grep -a -o '\[prebake-crac\] .*' "$out/logs/bake-with-prototype.log" | sort -u || true)
[ -n "$notes" ] && sed 's/^/  /' <<<"$notes"
move=$(grep -F 'classes read' <<<"$notes" | head -1 || true)
[[ -z $move || $move == *"constructor left alone"* ]] && fail "the prototype could not change Minecraft's constructor"

# wait_title <log> <pid>: the wall-clock time of the title screen, empty if the game stopped or took too long.
wait_title() {
  timeout "$limit" bash -c "tail -n +1 -f '$1' --pid=$2 | grep -a -m1 -q -E 'title-epoch-ms=|Crash report saved|Failed to start'" || true
  grep -a -o 'title-epoch-ms=[0-9]*' "$1" | head -1 | cut -d= -f2 || true
}

# finish <label> <log> <pid> <launch ms> <title ms or empty>: stops the game, notes the result.
finish() {
  local label=$1 log=$2 pid=$3 launch=$4 title=$5 status=0 stop
  [ -n "$title" ] && [ "$linger" -gt 0 ] && sleep "$linger"
  stop=$(date +%s%3N)
  kill -TERM "$pid" 2>/dev/null || true
  wait "$pid" 2>/dev/null || status=$?
  if [ -n "$title" ]; then
    printf '%s\t%s\t%s\n' "$label" "$(( title - launch ))" "$status" >>"$out/results.tsv"
    echo "[crac] [$label] title screen $(awk -v ms=$(( title - launch )) 'BEGIN { printf "%.2f", ms / 1000 }') s from launch (stopped, exit $status, $(( $(date +%s%3N) - stop )) ms to exit)"
  else
    echo "[crac] [$label] no title screen (exit $status); see $log" >&2
    return 1
  fi
}

# baked <label> <log name>: the baked game with the class data archive (recorded when the game exits if it is
# missing), as Prebake's agent starts it. Steam 'n' Rails' exit watchdog would kill the game before the archive is
# saved on a machine with NVIDIA's driver; the agent sets the same property for that.
baked() {
  local log=$out/logs/$2.log pid launch
  launch=$(date +%s%3N)
  (cd "$dir" && exec "$java" "-Xmx$heap" -XX:+AutoCreateSharedArchive "-XX:SharedArchiveFile=$archive" '-Xlog:cds*=off' \
    '-Xlog:aot*=off' -XX:+UnlockDiagnosticVMOptions -XX:+AllowArchivingWithJavaAgent -Drailways.shutdownWatchdogSeconds=120 \
    "-javaagent:$prebake_jar=baked" "-Dprebake.dir=$dir/.prebake" "@$work/jvm.args" "@$work/game.args" \
    ${game_extra[@]+"${game_extra[@]}"}) >"$log" 2>&1 &
  pid=$!
  finish "$1" "$log" "$pid" "$launch" "$(wait_title "$log" "$pid")"
}

# restore <label> <log name>: a restore from the checkpoint, in the same shell (a restored process keeps the dynamic
# linker's search path of the checkpoint run).
restore() {
  local log=$out/logs/$2.log pid launch
  if [ -f "$image-files/files.tsv" ]; then # temporary files the process had mapped, put back where they were
    while IFS=$'\t' read -r copy path; do cmp -s "$image-files/$copy" "$path" || cp -p "$image-files/$copy" "$path"; done <"$image-files/files.tsv"
  fi
  launch=$(date +%s%3N)
  # Sodium turns NVIDIA's threaded optimizations off in its environment while the mods load, before the checkpoint; a
  # restored process has the environment of its own launch.
  (cd "$dir" && exec env ${sodium:+__GL_THREADED_OPTIMIZATIONS=0} "$zulu" "-XX:CRaCRestoreFrom=$image") >"$log" 2>&1 &
  pid=$!
  finish "$1" "$log" "$pid" "$launch" "$(wait_title "$log" "$pid")"
}

# First launch with this bake: writes the class data archive (and the mods' config files, before the checkpoint).
echo "[crac] recording the class data archive"
rm -f "$archive"
baked record baked-record || fail "the first launch did not reach the title screen"
if [ -s "$archive" ]; then echo "  $(du -h "$archive" | cut -f1) archive"; else echo "[crac] no archive was saved: the baked runs go without one" >&2; fi
[ -f "$fml" ] || fail "no $fml after the first launch"

# The checkpoint: FML's early window off for this launch only, and no display, since nothing may connect to the
# display server before it. owo-lib leaves two handles on moddata/ open; Warp may drop them (they are never used).
echo "[crac] taking the checkpoint"
cp -p "$fml" "$fml_saved"
if grep -q '^earlyWindowControl' "$fml"; then
  sed -i 's/^earlyWindowControl *=.*/earlyWindowControl = false/' "$fml"
else
  echo 'earlyWindowControl = false' >>"$fml"
fi
status=0
# (The braces keep bash's "Killed" notice off the terminal: the JVM ends itself with SIGKILL after saving.)
{ (cd "$dir" && exec env -u DISPLAY -u WAYLAND_DISPLAY timeout "$limit" "$zulu" "-Xmx$heap" "-XX:CRaCCheckpointTo=$image" \
    -Dprebake.crac=checkpoint "-Dprebake.crac.files=$image-files" "-Djdk.crac.resource-policies=$here/crac-policies.yaml" \
    -Djdk.crac.collect-fd-stacktraces=true "-XX:CRaCAllowedOpenFilePrefixes=$dir/moddata" \
    "-javaagent:$prebake_jar=baked" "-Dprebake.dir=$dir/.prebake" "@$work/jvm.args" "@$work/game.args" \
    ${game_extra[@]+"${game_extra[@]}"}) >"$out/logs/checkpoint.log" 2>&1 || status=$?; } 2>/dev/null
put_back_fml
if [ "$status" -ne 137 ] || ! grep -a -q 'checkpoint at' "$out/logs/checkpoint.log" || [ -z "$(ls -A "$image" 2>/dev/null)" ]; then
  grep -a -o -E '\[prebake-crac\].*|CheckpointOpen[A-Za-z]*Exception: .*' "$out/logs/checkpoint.log" | sort | uniq -c | sort -rn | head -30 >&2 || true
  fail "the checkpoint failed (exit $status); see $out/logs/checkpoint.log"
fi
grep -a -o -E '\[prebake-crac\] (\+|checkpoint at).*' "$out/logs/checkpoint.log" | sed 's/^\[prebake-crac\] /  /' >"$out/checkpoint-timeline.txt" || true
echo "[crac] checkpoint: $(du -sh "$image" | cut -f1), $(grep -a -o 'checkpoint at [0-9]* ms' "$out/logs/checkpoint.log" | head -1) after the JVM started"

for (( round = 1; round <= runs; round++ )); do
  echo "[crac] round $round of $runs"
  if (( round % 2 )); then
    baked baked+archive "baked-$round" || true
    restore crac "crac-$round" || true
  else
    restore crac "crac-$round" || true
    baked baked+archive "baked-$round" || true
  fi
done

errors() { local n; n=$(grep -a -c '/ERROR\]' "$out/logs/$1.log" 2>/dev/null); echo "${n:-0}"; }
{
  echo "NeoForge $neoforge, $(ls "$dir/mods" | grep -c '\.jar$') mod jars (the prototype included), heap $heap, game args: ${game_extra[*]:-none}"
  echo "JDKs: baked runs $("$java" -version 2>&1 | sed -n 2p); CRaC $("$zulu" -version 2>&1 | sed -n 2p)"
  echo "$notes"
  echo
  echo "title screen, seconds from launch:"
  for mode in baked+archive crac; do
    times=$(awk -F'\t' -v m="$mode" '$1 == m { printf "%.2f\n", $2 / 1000 }' "$out/results.tsv" 2>/dev/null || true)
    if [ -z "$times" ]; then printf '  %-14s no runs\n' "$mode"; continue; fi
    median=$(sort -n <<<"$times" | awk '{ t[NR] = $1 } END { printf "%.2f", NR % 2 ? t[(NR + 1) / 2] : (t[NR / 2] + t[NR / 2 + 1]) / 2 }')
    printf '  %-14s median %s  (runs: %s)\n' "$mode" "$median" "$(tr '\n' ' ' <<<"$times" | sed 's/ $//')"
  done
  echo
  echo "OpenGL at the title screen:"
  for log in baked-1 crac-1; do
    echo "  $log: $(grep -a -o -E '\[prebake-crac\] \+[0-9]+ ms title screen, .*' "$out/logs/$log.log" 2>/dev/null | head -1 \
      | sed -E 's/^.*title screen, //; s/ \([^)]*\)$//')"
  done
  echo "ERROR lines (log4j): first baked run $(errors baked-1); checkpoint run + first restore $(( $(errors checkpoint) + $(errors crac-1) ))"
  echo
  echo "checkpoint $(du -sh "$image" | cut -f1); timeline of the checkpoint run (ms after the JVM started):"
  cat "$out/checkpoint-timeline.txt"
  echo "timeline of the first restore (ms after the restore):"
  grep -a -o -E '\[prebake-crac\] \+.*' "$out/logs/crac-1.log" 2>/dev/null | sed 's/^\[prebake-crac\] /  /' || true
} >"$out/summary.txt"
echo
cat "$out/summary.txt"
echo
echo "[crac] summary: $out/summary.txt"
