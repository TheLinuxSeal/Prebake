#!/usr/bin/env bash
# Training run for `prebake native`: starts the baked server under GraalVM's tracing agent, exercises it from the
# console and stops it. The agent merges the reflection, resource, JNI and proxy use it saw into
# <server-dir>/prebake/native/agent-config, which `prebake native` compiles in.
#
#   scripts/native-trace.sh <server-dir> [graalvm-dir]      (graalvm-dir defaults to $GRAALVM_HOME)
#   TRACE_COMMANDS="a.commands b.commands"                   extra console commands to run, e.g. a mod's
#                                                            workload (one command per line, # comments)
#
# A console-only run cannot exercise player connections (login, chunk sending, encryption): for those, also join
# the server during a manual run (PREBAKE_TRACE=1 JAVA=<graalvm>/bin/java <server-dir>/prebake/run-server.sh).
set -euo pipefail

if [ "$#" -lt 1 ]; then
  sed -n '2,11p' "$0" >&2
  exit 2
fi

server_dir=$(cd "$1" && pwd)
graalvm=${2:-${GRAALVM_HOME:-}}
[ -n "$graalvm" ] || { echo "pass a GraalVM directory or set GRAALVM_HOME" >&2; exit 2; }
[ -x "$graalvm/bin/java" ] || { echo "no java in $graalvm/bin" >&2; exit 2; }
graalvm=$(cd "$graalvm" && pwd) # run-server.sh changes directory
bake_dir="$server_dir/prebake"
[ -x "$bake_dir/run-server.sh" ] || { echo "no bake in $bake_dir; run prebake bake first" >&2; exit 2; }

mkdir -p "$bake_dir/native"
log="$bake_dir/native/trace-$(date +%Y%m%d-%H%M%S).log"
fifo=$(mktemp -u)
mkfifo "$fifo"

PREBAKE_TRACE=1 JAVA="$graalvm/bin/java" "$bake_dir/run-server.sh" nogui <"$fifo" >"$log" 2>&1 &
pid=$!
exec 3>"$fifo"
rm "$fifo"

# wait_for <extended regex> <count> <timeout seconds>: until the log has <count> matching lines.
wait_for() {
  local deadline=$((SECONDS + $3))
  while [ "$(grep -cE "$1" "$log" || true)" -lt "$2" ]; do
    if ! kill -0 "$pid" 2>/dev/null; then echo "server exited early; see $log" >&2; exit 1; fi
    if [ "$SECONDS" -ge "$deadline" ]; then echo "timed out waiting for /$1/; see $log" >&2; kill "$pid"; exit 1; fi
    sleep 0.5
  done
}
send() { printf '%s\n' "$*" >&3; }
sprints=0
sprint() { send "tick sprint $1"; sprints=$((sprints + 1)); wait_for 'Sprint completed' "$sprints" 1800; }

echo "training run (agent is slow; this takes a few minutes); log: $log"
wait_for 'Done \(' 1 1800

# Chunk generation and loading, entities with AI, combat, explosions, weather, block and item handling.
send "forceload add -64 -64 63 63"
wait_for 'force load' 1 1800  # "...to be force loaded" or "No chunks were marked for force loading"
send "difficulty hard"
send "time set night"
send "weather thunder"
for mob in villager cow sheep chicken zombie skeleton creeper spider; do
  send "execute positioned 8 0 8 positioned over motion_blocking_no_leaves run summon $mob"
done
send "execute positioned 24 0 24 positioned over motion_blocking_no_leaves run summon tnt ~ ~ ~ {fuse:40}"
send "execute positioned 8 0 8 positioned over motion_blocking_no_leaves run summon item ~ ~2 ~ {Item:{id:\"minecraft:diamond\",count:1}}"
send "execute positioned -16 0 -16 positioned over motion_blocking_no_leaves run fill ~ ~ ~ ~4 ~4 ~4 minecraft:water"
sprint 400

for file in ${TRACE_COMMANDS:-}; do
  while IFS= read -r line || [ -n "$line" ]; do
    case "$line" in ''|'#'*) continue ;; esac
    send "$line"
  done <"$file"
  sprint 400
done

send "kill @e[type=!minecraft:player]"
sprint 100
send "save-all flush"
wait_for 'Saved the game' 1 600
send "stop"
exec 3>&-
wait "$pid" || true

echo "agent configuration: $bake_dir/native/agent-config"
ls -l "$bake_dir/native/agent-config"
