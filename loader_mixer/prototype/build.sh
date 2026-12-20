#!/usr/bin/env bash
# build.sh <client dir> <out jar>: compiles the prototype against that client's NeoForge 21.1 and Connector, in the
# Minecraft launcher's directory layout (scripts/setup-neoforge.sh). Uses JAVA_HOME's JDK, or the one on PATH.
set -euo pipefail
[ $# = 2 ] || { sed -n '2,3p' "$0"; exit 2; }
here=$(cd "$(dirname "$0")" && pwd)
dir=$(cd "$1" && pwd)
out=$2
bin=${JAVA_HOME:+$JAVA_HOME/bin/}
work=$(mktemp -d); trap 'rm -rf "$work"' EXIT
connector=$(ls "$dir"/mods/connector-*-full.jar)
unzip -qj "$connector" 'META-INF/jarjar/org.sinytra.connector-*-mod.jar' -d "$work/connector"
patched=$(ls "$dir"/libraries/net/neoforged/neoforge/*/neoforge-*-client.jar) # Minecraft with NeoForge's changes
cp=$patched:$connector:$(ls "$work"/connector/*.jar):$(find "$dir/libraries" -name '*.jar' ! -name '*installer*' | tr '\n' ':')
mixinextras=$(unzip -Z1 "$(ls "$dir"/libraries/net/neoforged/neoforge/*/neoforge-*-universal.jar)" | grep -m1 'mixinextras.*jar$' || true)
[ -n "$mixinextras" ] && unzip -qj "$(ls "$dir"/libraries/net/neoforged/neoforge/*/neoforge-*-universal.jar)" "$mixinextras" -d "$work/extras" && cp=$cp:$(ls "$work"/extras/*.jar)
# The choice between builds runs before any mod is loaded. NeoForge loads such a jar apart, so the mod itself is inside.
mkdir "$work/mod" "$work/choice"; cp -r "$here/resources/." "$work/mod/"; cp -r "$here/choice-resources/." "$work/choice/"
compile() { find "$here/src/loader_mixer/$1" -name '*.java' -print0 | xargs -0 "${bin}javac" --release 21 -proc:none -nowarn -Xlint:none -cp "$cp" -d "$work/$2"; }
compile proto mod; compile choice choice
(cd "$work/mod" && "${bin}jar" cf "$work/choice/META-INF/jarjar/loader-mixer-mod.jar" .)
printf 'Automatic-Module-Name: loader_mixer.choice\n' > "$work/manifest"
(cd "$work/choice" && "${bin}jar" cfm "$work/out.jar" "$work/manifest" .)
mv "$work/out.jar" "$out"; echo "built $out"
