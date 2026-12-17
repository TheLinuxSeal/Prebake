#!/usr/bin/env bash
# Client benchmark: normal Fabric (Knot), baked, and baked with a JDK AOT cache, in alternating order, then medians.
#
#   scripts/bench-client.sh <client-dir> <world> [runs-per-mode] [game args...]
#   scripts/bench-client.sh --summary <results-dir>
#
# <client-dir> is an install from setup-test-client.sh with the bench mod (./gradlew benchMod -PclientDir=<client-dir>),
# baked after the mod was added (prebake bake --client-dir <client-dir>). <world> is a world's folder name in
# <client-dir>/saves: each run opens a fresh copy, with the player where the world was saved. Game args go to every run,
# e.g. --width 1920 --height 1080 (the default window is 854x480).
#
# Environment: PREBAKE_BENCH_SETTLE and PREBAKE_BENCH_MEASURE (seconds after joining, default 20 and 40),
# PREBAKE_BENCH_MODES (default "knot baked baked+aot"; also "native", the executable from prebake native --client-dir),
# PREBAKE_BENCH_TIMEOUT (seconds per run, default 900), JAVA_OPTS (replaces the launcher's default JVM options in the
# JVM modes; the native mode takes NATIVE_OPTS, default -Xmx4G).
set -euo pipefail

modes=${PREBAKE_BENCH_MODES:-knot baked baked+aot}

summary() {
  jq -rs --arg modes "$modes" '
    def median: map(select(. != null)) | sort
      | if length == 0 then null elif length % 2 == 1 then .[(length - 1) / 2] else (.[length / 2 - 1] + .[length / 2]) / 2 end;
    # $d decimals; -1: a whole number as is, else one decimal (medians of counts).
    def fmt($d): if . == null then "-"
      elif $d < 0 then (if . == floor then tostring else fmt(1) end)
      else pow(10; $d) as $m | (. * $m | round) as $c
        | if $d == 0 then ($c | tostring)
          else ($c / $m | floor | tostring) + "." + ($c % $m | tostring | if length < $d then ("0" * ($d - length)) + . else . end) end
      end;
    def lpad($n): tostring | if length < $n then (" " * ($n - length)) + . else . end;
    def rpad($n): tostring | if length < $n then . + (" " * ($n - length)) else . end;
    ($modes | split(" ") | map(select(. != ""))) as $labels
    | map(select(.error == null)) as $ok
    | (map(select(.error != null)) | map("failed run (\(.label)): \(.error)")[]),
      ($ok | map(select(.label | IN($labels[]))) | first // empty
        | "render distance \(.render_distance), simulation \(.simulation_distance), window \(.window), FPS limit \(.framerate_limit), vsync \(.vsync), heap \(.max_heap_mb) MB, Minecraft \(.minecraft), Java \(.java)"),
      "medians; FPS percentiles are frame times (p98 FPS = 1000 / 98th-percentile frame time in ms)",
      "",
      ("" | rpad(28)) + ($labels | map(lpad(11)) | join("")),
      ([
        ["runs", null, -1],
        ["mods start (s)", ["startup_s", "pre_launch"], 2],
        ["title screen (s)", ["startup_s", "title_screen"], 2],
        ["world join (s)", ["world_join_s"], 2],
        ["loading: avg FPS", ["loading", "avg_fps"], 1],
        ["loading: p99.5 FPS", ["loading", "p99_5_fps"], 1],
        ["loading: frames > 50 ms", ["loading", "over_50ms"], -1],
        ["steady: avg FPS", ["steady", "avg_fps"], 1],
        ["steady: p50 FPS", ["steady", "p50_fps"], 1],
        ["steady: p98 FPS", ["steady", "p98_fps"], 1],
        ["steady: p99.5 FPS", ["steady", "p99_5_fps"], 1],
        ["steady: frames > 50 ms", ["steady", "over_50ms"], -1]
      ][] as $row
      | ($row[0] | rpad(28)) + ($labels | map(. as $label | [$ok[] | select(.label == $label)] as $runs
          | (if $row[1] == null then ($runs | length) else ($runs | map(getpath($row[1])) | median) end) | fmt($row[2]) | lpad(11)) | join("")))
  ' "$1"
}

if [ "${1:-}" = --summary ]; then
  [ $# -eq 2 ] && [ -f "$2/results.jsonl" ] || { echo "usage: $0 --summary <results-dir with results.jsonl>" >&2; exit 2; }
  summary "$2/results.jsonl"
  exit 0
fi

[ $# -ge 2 ] || { sed -n '2,15p' "$0" >&2; exit 2; }
dir=$(cd "$1" && pwd)
world=$2
runs=${3:-3}
shift $(( $# >= 3 ? 3 : 2 ))
game_args=("$@")

command -v jq >/dev/null || { echo "jq is required" >&2; exit 1; }
[[ $runs =~ ^[1-9][0-9]*$ ]] || { echo "runs-per-mode must be a positive number, not $runs" >&2; exit 2; }
[ -x "$dir/prebake/run-client.sh" ] && [ -x "$dir/prebake/run-client-knot.sh" ] \
  || { echo "no baked client in $dir/prebake: run prebake bake --client-dir $1 first" >&2; exit 1; }
compgen -G "$dir/mods/prebake-bench*.jar" >/dev/null \
  || { echo "the bench mod is not in $dir/mods: run ./gradlew benchMod -PclientDir=$1, then bake again" >&2; exit 1; }
[ -f "$dir/saves/$world/level.dat" ] \
  || { echo "no world folder '$world' in $dir/saves (use the folder name, not the name shown in game)" >&2; exit 1; }
for mode in $modes; do
  case $mode in knot|baked|baked+aot|native) ;; *) echo "unknown mode $mode (knot, baked, baked+aot, native)" >&2; exit 2 ;; esac
done
if [[ " $modes " == *" native "* ]] && [ ! -x "$dir/prebake/run-native-client.sh" ]; then
  echo "no native client in $dir/prebake: run prebake native --client-dir $1 first (after a PREBAKE_TRACE=1 training run)" >&2
  exit 1
fi

out=$dir/prebake-bench/$(date -u +%Y%m%d-%H%M%S)
mkdir -p "$out/logs"
export PREBAKE_BENCH_WORLD=$world PREBAKE_BENCH_OUT=$out
echo "[bench] results in $out"

# run <label> <log name> <env...> -- : one game run; returns non-zero if it did not exit cleanly.
run() {
  local label=$1 log=$out/logs/$2.log script=$dir/prebake/run-client.sh
  shift 2
  [ "$label" = knot ] && script=$dir/prebake/run-client-knot.sh
  [ "$label" = native ] && script=$dir/prebake/run-native-client.sh
  local start=$SECONDS status=0
  env PREBAKE_BENCH_LABEL="$label" "$@" timeout "${PREBAKE_BENCH_TIMEOUT:-900}" "$script" ${game_args[@]+"${game_args[@]}"} >"$log" 2>&1 || status=$?
  local line
  line=$(grep -F "[$label] title screen" "$log" | tail -1 | sed -E 's/^.*(\[[^]]*\] title screen)/\1/; s/; results in .*//' || true)
  if [ "$status" -eq 0 ] && [ -n "$line" ]; then
    echo "[bench] $line ($(( SECONDS - start )) s)"
  else
    echo "[bench] $label run failed (exit $status, $(( SECONDS - start )) s); see $log" >&2
    return 1
  fi
}

if [[ " $modes " == *" baked+aot "* ]]; then
  # A fresh cache each time: one recorded for an older bake or JDK would be rejected or stale.
  rm -f "$dir/prebake/client.aot"
  echo "[bench] training run for the AOT cache (the JDK writes it on exit)"
  if ! run aot-training aot-training PREBAKE_AOT=record || [ ! -f "$dir/prebake/client.aot" ]; then
    echo "[bench] no AOT cache was written; skipping baked+aot" >&2
    modes=${modes//baked+aot/}
  fi
fi

read -ra order <<<"$modes"
for (( round = 1; round <= runs; round++ )); do
  echo "[bench] round $round of $runs"
  # Rotate the order each round, so no mode always runs first (cold disk cache) or right after another.
  for (( i = 0; i < ${#order[@]}; i++ )); do
    mode=${order[$(( (i + round - 1) % ${#order[@]} ))]}
    case $mode in
      knot) run knot "knot-$round" || true ;;
      baked) run baked "baked-$round" PREBAKE_AOT=off || true ;;
      baked+aot) run baked+aot "baked+aot-$round" PREBAKE_AOT=use || true ;;
      native) run native "native-$round" || true ;;
    esac
  done
done

echo
[ -f "$out/results.jsonl" ] || { echo "[bench] no results were written" >&2; exit 1; }
summary "$out/results.jsonl" | tee "$out/summary.txt"
