#!/usr/bin/env bash
# Writes create-template.commands, the Create benchmark world for scripts/bench-server.sh (BENCH_TEMPLATE_COMMANDS).
# Machinery that keeps running with nobody nearby, one cell every 32 blocks on an 8x8 grid over the force-loaded
# area, at y 200 (above the terrain). Each cell has:
#   - a rotating contraption: a plank cross on a radial chassis, on a mechanical bearing turned by a creative motor
#     (the structure is placed before the motor, because the bearing assembles when it starts turning);
#   - an encased fan blowing upward, with four items hovering in its air current (they never despawn);
#   - a creative motor driving a line of 24 shafts.
# 64 contraptions, 64 fans, 256 items and about 1,900 kinetic block entities in all.
set -euo pipefail
cd "$(dirname "$0")"

center() { # block coordinate -> the coordinate of its center, e.g. -106 -> -105.5
  if [ "$1" -ge 0 ]; then echo "$1.5"; else echo "-$(( -$1 - 1 )).5"; fi
}

{
  echo "# Create benchmark world for Create Fly (26.3). Written by make-create-template.sh: edit that, not this."
  for x in -112 -80 -48 -16 16 48 80 112; do
    for z in -112 -80 -48 -16 16 48 80 112; do
      fan=$((x + 6))
      echo "# cell $x $z"
      echo "setblock $x 202 $z create:radial_chassis[axis=y,sticky_north=true,sticky_south=true,sticky_east=true,sticky_west=true]"
      echo "setblock $((x + 1)) 202 $z minecraft:oak_planks"
      echo "setblock $((x - 1)) 202 $z minecraft:oak_planks"
      echo "setblock $x 202 $((z + 1)) minecraft:oak_planks"
      echo "setblock $x 202 $((z - 1)) minecraft:oak_planks"
      echo "setblock $x 201 $z create:mechanical_bearing[facing=up]"
      echo "setblock $x 200 $z create:creative_motor[facing=up]"
      echo "setblock $fan 201 $z create:encased_fan[facing=up]"
      echo "setblock $fan 200 $z create:creative_motor[facing=up]"
      for y in 203 204 205 206; do
        echo "summon minecraft:item $(center $fan) $y $(center $z) {Item:{id:\"minecraft:iron_ingot\",count:1},Age:-32768,PickupDelay:32767}"
      done
      echo "setblock $x 200 $((z + 6)) create:creative_motor[facing=east]"
      echo "fill $((x + 1)) 200 $((z + 6)) $((x + 24)) 200 $((z + 6)) create:shaft[axis=x]"
    done
  done
} >create-template.commands
