#!/usr/bin/env bash
# Compares a Fabric dedicated server on Knot (normal Fabric) with its baked form.
#
#   scripts/bench-server.sh <server-dir> [runs-per-mode] [sprint-ticks]
#
# Measures, per run:
#   wall_done   seconds from JVM start to the "Done" line (Fabric, mods, bootstrap, world load)
#   mc_done     the server's own "Done (Xs)" figure (world load and server init only)
#   tps / mspt  /tick sprint throughput, after a warm-up sprint of the same length
#
# Modes: knot, baked, baked-aot (a JDK AOT cache, recorded once by a training run of the same workload), and
# native when prebake native has built one. BENCH_MODES picks a subset, e.g. BENCH_MODES="baked native".
# native-<name> runs <server-dir>/prebake/run-native-<name>.sh, to compare native builds (copies of run-native.sh
# that start other executables). baked@<option>[@<option>...] is the baked mode with extra JVM options, to compare
# JVM settings: BENCH_MODES="baked baked@-XX:+UseCompactObjectHeaders".
# Runs are interleaved across modes. JAVA_OPTS (default "-Xms4G -Xmx4G") applies to every mode; the native
# executable understands -Xms/-Xmx too.
#
# Needs a baked server (prebake bake) and eula=true. On first use it builds a benchmark world, saved as
# <server-dir>/bench-template: 256 force-loaded chunks around 0,0 with villagers and cows. Every measured run
# starts from a fresh copy of it. It also sets pause-when-empty-seconds very high in server.properties, so the
# server keeps ticking without players. Results go to <server-dir>/prebake-bench/.
#
# Mod-specific workloads (see scripts/bench-workloads/), as files of console commands, # for comments:
#   BENCH_TEMPLATE_COMMANDS  run once while building the benchmark world, so their result is saved in it
#                            (delete <server-dir>/bench-template after changing them)
#   BENCH_RUN_COMMANDS       run right before each measured sprint (and the AOT training sprint)
set -euo pipefail

server=$(cd "${1:?usage: bench-server.sh <server-dir> [runs-per-mode] [sprint-ticks]}" && pwd)
runs=${2:-3}
ticks=${3:-3000}
export JAVA_OPTS=${JAVA_OPTS:--Xms4G -Xmx4G}

out=$server/prebake-bench
template=$server/bench-template
level=$(sed -n 's/^level-name=//p' "$server/server.properties")
level=${level:-world}
results=$out/results.csv

[ -x "$server/prebake/run-server.sh" ] || { echo "not baked: run prebake bake --server-dir $server first" >&2; exit 1; }
grep -q '^eula=true' "$server/eula.txt" 2>/dev/null || { echo "eula=true is not set in $server/eula.txt" >&2; exit 1; }
mkdir -p "$out"

server_pid=
log=

start_server() { # mode log
  local mode=$1 fifo extra=
  log=$2
  case $mode in baked@*) extra=${mode#baked@}; extra=${extra//@/ } ;; esac
  fifo=$(mktemp -u "$out/stdin.XXXXXX")
  mkfifo "$fifo"

  case $mode in
    knot) (cd "$server" && exec java $JAVA_OPTS -jar fabric-server-launch.jar nogui) <"$fifo" >"$log" 2>&1 & ;;
    baked) PREBAKE_AOT=off "$server/prebake/run-server.sh" nogui <"$fifo" >"$log" 2>&1 & ;;
    baked@*) PREBAKE_AOT=off JAVA_OPTS="$JAVA_OPTS $extra" "$server/prebake/run-server.sh" nogui <"$fifo" >"$log" 2>&1 & ;;
    baked-aot) PREBAKE_AOT=use "$server/prebake/run-server.sh" nogui <"$fifo" >"$log" 2>&1 & ;;
    baked-aot-record) PREBAKE_AOT=record "$server/prebake/run-server.sh" nogui <"$fifo" >"$log" 2>&1 & ;;
    native) "$server/prebake/run-native.sh" nogui <"$fifo" >"$log" 2>&1 & ;;
    native-*) "$server/prebake/run-$mode.sh" nogui <"$fifo" >"$log" 2>&1 & ;;
    *) echo "unknown mode $mode" >&2; exit 2 ;;
  esac

  server_pid=$!
  exec 3>"$fifo" # the server's stdin; keeping it open keeps the console alive
  rm -f "$fifo"
}

send() { printf '%s\n' "$*" >&3; }

send_file() { # file of console commands; blank lines and # comments are skipped
  [ -n "${1:-}" ] || return 0
  local line
  while IFS= read -r line || [ -n "$line" ]; do
    case $line in "" | "#"*) continue ;; esac
    send "$line"
  done <"$1"
}

# Waits until the log has at least <count> lines matching <regex>.
wait_for() { # regex [count] [timeout-seconds]
  local regex=$1 count=${2:-1} timeout=${3:-600} waited=0
  while [ "$(grep -cE "$regex" "$log" || true)" -lt "$count" ]; do
    if ! kill -0 "$server_pid" 2>/dev/null; then
      echo "server exited while waiting for /$regex/; see $log" >&2; exit 1
    fi
    if [ "$waited" -ge $((timeout * 10)) ]; then
      echo "timed out waiting for /$regex/; see $log" >&2; kill "$server_pid"; exit 1
    fi
    sleep 0.1
    waited=$((waited + 1))
  done
}

stop_server() {
  send stop
  wait "$server_pid" || true
  exec 3>&-
}

now() { date +%s.%N; }

sprint() { # ticks, then nth sprint report to wait for
  send "tick sprint $1"
  wait_for 'Sprint completed with' "$2" 1200
}

make_template() {
  [ -d "$template" ] && return

  echo "building benchmark world (once)"
  if grep -q '^pause-when-empty-seconds=' "$server/server.properties"; then
    sed -i 's/^pause-when-empty-seconds=.*/pause-when-empty-seconds=1000000/' "$server/server.properties"
  else
    echo 'pause-when-empty-seconds=1000000' >>"$server/server.properties"
  fi

  rm -rf "${server:?}/$level"
  start_server baked "$out/template.log"
  wait_for 'Done \('
  send "forceload add -128 -128 127 127"
  wait_for 'to be force loaded'
  sleep 20 # let the 256 chunks generate at normal speed

  local x z
  for x in -112 -80 -48 -16 16 48 80 112; do
    for z in -112 -80 -48 -16 16 48 80 112; do
      for mob in villager villager cow cow; do
        send "execute positioned $x 0 $z positioned over motion_blocking_no_leaves run summon minecraft:$mob ~ ~ ~"
      done
    done
  done

  send_file "${BENCH_TEMPLATE_COMMANDS:-}"
  sprint 600 1
  send "execute if entity @e[type=minecraft:villager]"
  send "execute if entity @e"
  wait_for 'Test passed' 2
  echo "  $(grep -E 'Test passed' "$log" | sed -n 1p | sed 's/.*Count: /villagers: /'), $(grep -E 'Test passed' "$log" | sed -n 2p | sed 's/.*Count: /entities: /')"
  send "save-all flush"
  wait_for 'Saved the game'
  stop_server
  cp -a "$server/$level" "$template"
}

run_once() { # mode index
  local mode=$1 index=$2 t0 t_done mc_done report tps mspt
  rm -rf "${server:?}/$level"
  cp -a "$template" "$server/$level"

  t0=$(now)
  start_server "$mode" "$out/$mode-$index.log"
  wait_for 'Done \('
  t_done=$(echo "$(now) - $t0" | bc)
  mc_done=$(grep -oE 'Done \([0-9.]+s\)' "$log" | grep -oE '[0-9.]+')

  sprint "$ticks" 1 # warm-up
  send_file "${BENCH_RUN_COMMANDS:-}"
  sprint "$ticks" 2
  report=$(grep -E 'Sprint completed with' "$log" | tail -1)
  tps=$(sed -E 's/.*with ([0-9.,]+) ticks per second.*/\1/' <<<"$report" | tr -d ,)
  mspt=$(sed -E 's/.*or ([0-9.,]+) ms per tick.*/\1/' <<<"$report" | tr -d ,)
  stop_server

  printf '%s,%s,%.2f,%s,%s,%s\n' "$mode" "$index" "$t_done" "$mc_done" "$tps" "$mspt" >>"$results"
  printf '  %-10s run %d: done after %6.2f s (server says %s s), %s TPS, %s ms/tick\n' "$mode" "$index" "$t_done" "$mc_done" "$tps" "$mspt"
}

make_template

default_modes="knot baked baked-aot"
[ ! -x "$server/prebake/run-native.sh" ] || default_modes="$default_modes native"
modes=${BENCH_MODES:-$default_modes}

if [[ " $modes " == *" baked-aot "* ]]; then
  echo "recording the JDK AOT cache (training run)"
  rm -f "$server/prebake/server.aot"
  rm -rf "${server:?}/$level"
  cp -a "$template" "$server/$level"
  start_server baked-aot-record "$out/aot-record.log"
  wait_for 'Done \('
  send_file "${BENCH_RUN_COMMANDS:-}"
  sprint "$ticks" 1
  stop_server
  [ -s "$server/prebake/server.aot" ] || { echo "no AOT cache was written; see $out/aot-record.log" >&2; exit 1; }
fi

echo "mode,run,wall_done_s,mc_done_s,tps,mspt" >"$results"
echo "benchmark: $runs runs per mode ($modes), $ticks-tick sprints, JAVA_OPTS=$JAVA_OPTS"
[ -z "${BENCH_TEMPLATE_COMMANDS:-}${BENCH_RUN_COMMANDS:-}" ] || echo "workload: ${BENCH_TEMPLATE_COMMANDS:-none} / ${BENCH_RUN_COMMANDS:-none}"

for i in $(seq 1 "$runs"); do
  for mode in $modes; do
    run_once "$mode" "$i"
  done
done

echo
echo "medians:"
for mode in $modes; do
  median() { grep "^$mode," "$results" | cut -d, -f"$1" | sort -g | awk '{ v[NR] = $1 } END { print (NR % 2) ? v[(NR + 1) / 2] : (v[NR / 2] + v[NR / 2 + 1]) / 2 }'; }
  printf '  %-10s done after %6.2f s (server says %s s), %s TPS, %s ms/tick\n' "$mode" "$(median 3)" "$(median 4)" "$(median 5)" "$(median 6)"
done
echo "raw results: $results"
