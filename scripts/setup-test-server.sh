#!/usr/bin/env bash
# Sets up a Fabric dedicated server to try prebake bake on: vanilla server + Fabric Loader + mixin-heavy mods.
#
#   scripts/setup-test-server.sh [dir] [minecraft-version] [loader-version]
#
# Defaults: run/server, and the latest stable Minecraft and Fabric Loader versions Fabric knows.
# Mods: $PREBAKE_TEST_MODS (Modrinth project slugs), default "fabric-api lithium ferrite-core krypton servercore".
#
# This does not accept Minecraft's EULA. Until you set eula=true in <dir>/eula.txt yourself, the server
# (baked or not) stops at the EULA check, after Fabric and the mods have initialized and the game has bootstrapped.
set -euo pipefail

dir=${1:-run/server}
mc=${2:-}
loader=${3:-}
mods=${PREBAKE_TEST_MODS:-fabric-api lithium ferrite-core krypton servercore}

meta=https://meta.fabricmc.net/v2
modrinth=https://api.modrinth.com/v2
user_agent="prebake-test-setup"

# macOS has shasum instead of the coreutils tools.
if ! command -v sha1sum >/dev/null && command -v shasum >/dev/null; then
  sha1sum() { shasum -a 1 "$@"; }
  sha512sum() { shasum -a 512 "$@"; }
fi

for tool in curl jq java sha512sum; do
  command -v "$tool" >/dev/null || { echo "missing required tool: $tool" >&2; exit 1; }
done

fetch() { curl -fsS --retry 3 -A "$user_agent" "$@"; }

[ -n "$mc" ] || mc=$(fetch "$meta/versions/game" | jq -r '[.[] | select(.stable)][0].version')
[ -n "$loader" ] || loader=$(fetch "$meta/versions/loader" | jq -r '[.[] | select(.stable)][0].version')
installer_url=$(fetch "$meta/versions/installer" | jq -r '[.[] | select(.stable)][0].url')

echo "Minecraft $mc, Fabric Loader $loader -> $dir"
mkdir -p "$dir/mods"
dir=$(cd "$dir" && pwd)

installer="$dir/.fabric-installer.jar"
fetch -o "$installer" "$installer_url"
java -jar "$installer" server -dir "$dir" -mcversion "$mc" -loader "$loader" -downloadMinecraft
rm -f "$installer"

game_versions=$(jq -rn --arg v "$mc" '[$v] | @uri')
loaders=$(jq -rn '["fabric"] | @uri')

for slug in $mods; do
  version=$(fetch "$modrinth/project/$slug/version?loaders=$loaders&game_versions=$game_versions" | jq -c '.[0] // empty')

  if [ -z "$version" ]; then
    echo "  $slug: no Fabric build for $mc, skipped" >&2
    continue
  fi

  file=$(jq -c '(.files | map(select(.primary)) | .[0]) // .files[0]' <<<"$version")
  name=$(jq -r .filename <<<"$file")
  url=$(jq -r .url <<<"$file")
  sha512=$(jq -r .hashes.sha512 <<<"$file")

  case "$name" in */* | .* | "") echo "  $slug: unexpected file name '$name', skipped" >&2; continue ;; esac

  fetch -o "$dir/mods/$name" "$url"
  echo "$sha512  $dir/mods/$name" | sha512sum --check --quiet || { rm -f "$dir/mods/$name"; exit 1; }
  echo "  $slug: $(jq -r .version_number <<<"$version") ($name)"
done

cat <<EOF

Done. Next:
  ./gradlew jar
  java -jar build/libs/prebake.jar bake --server-dir $dir
  $dir/prebake/run-server.sh

For comparison, the same server on Knot (normal Fabric):
  (cd $dir && java -jar fabric-server-launch.jar nogui)
EOF
