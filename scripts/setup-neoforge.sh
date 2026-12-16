#!/usr/bin/env bash
# Sets up a NeoForge dedicated server or client from a pack list, to try Prebake on:
#
#   scripts/setup-neoforge.sh server <dir> <pack file> [neoforge-version]
#   scripts/setup-neoforge.sh client <dir> <pack file> [neoforge-version]
#
# The pack file has "<Modrinth project id> <version number or version id> [name]" lines (# starts a comment). Where a
# version number has builds for several loaders, the NeoForge one is taken, then Forge, then Fabric (for Sinytra
# Connector). A server skips mods Modrinth marks as unsupported on servers; a client gets every mod, since singleplayer
# runs a server in the client (and Modrinth marks some libraries as server-only that client mods need, such as
# Lithostitched for Tectonic). Default NeoForge: the latest 21.1 release.
#
# server: what NeoForge's installer installs for a server, and the mods. This does not accept Minecraft's EULA: until
#   you set eula=true in <dir>/eula.txt yourself, the server stops at the EULA check, after NeoForge has loaded the
#   mods.
# client: the vanilla client in the Minecraft launcher's directory layout (scripts/setup-test-client.sh, with its
#   assets), NeoForge's launcher profile from its installer, and the mods.
set -euo pipefail

[ $# -ge 3 ] || { sed -n '2,17p' "$0" | sed 's/^# \{0,1\}//'; exit 2; }
side=$1
dir=$2
pack=$3
neoforge=${4:-}
case "$side" in server | client) ;; *) echo "first argument: server or client" >&2; exit 2 ;; esac

minecraft=1.21.1
maven=https://maven.neoforged.net/releases/net/neoforged/neoforge
modrinth=https://api.modrinth.com/v2
user_agent="prebake-test-setup"

if ! command -v sha512sum >/dev/null && command -v shasum >/dev/null; then
  sha512sum() { shasum -a 512 "$@"; }
fi

for tool in curl jq java sha512sum; do
  command -v "$tool" >/dev/null || { echo "missing required tool: $tool" >&2; exit 1; }
done

fetch() { curl -fsS --retry 3 -A "$user_agent" "$@"; }

[ -n "$neoforge" ] || neoforge=$(fetch "$maven/maven-metadata.xml" | grep -o '<version>21\.1\.[0-9]*</version>' \
  | sed 's/<[^>]*>//g' | sort -t. -k3,3n | tail -1)

echo "NeoForge $neoforge $side -> $dir"
mkdir -p "$dir/mods"
dir=$(cd "$dir" && pwd)

if [ "$side" = client ]; then
  "$(dirname "$0")/setup-test-client.sh" "$dir" "$minecraft" none
  # The installer adds its profile to the launcher's profile list, and refuses to run without one.
  [ -f "$dir/launcher_profiles.json" ] || echo '{"profiles": {}}' >"$dir/launcher_profiles.json"
fi

installer="$dir/.neoforge-installer.jar"
fetch -o "$installer" "$maven/$neoforge/neoforge-$neoforge-installer.jar"
(cd "$dir" && java -jar "$installer" "--install-$side" "$dir" >/dev/null)
rm -f "$installer" "$dir/.neoforge-installer.jar.log"

# Prefer NeoForge, then Forge, then Fabric builds, then 1.21.1 ones.
pick='def rank: [(if (.loaders | index("neoforge")) then 0 elif (.loaders | index("forge")) then 1
                  elif (.loaders | index("fabric")) then 2 else 3 end),
                 (if (.game_versions | index("1.21.1")) then 0 else 1 end)];
      ([.[] | select(.id == $v)] | if length > 0 then . else [] end) as $byId
      | (if ($byId | length) > 0 then $byId else [.[] | select(.version_number == $v)] end)
      | sort_by(rank) | .[0] // empty'

grep -v '^\s*#' "$pack" | while read -r project version name; do
  [ -n "$project" ] || continue
  label=${name:-$project}

  if [ "$side" = server ] && [ "$(fetch "$modrinth/project/$project" | jq -r .server_side)" = unsupported ]; then
    echo "  $label: client only, skipped"
    continue
  fi

  chosen=$(fetch "$modrinth/project/$project/version" | jq -c --arg v "$version" "$pick")
  if [ -z "$chosen" ]; then
    echo "  $label: version $version not found, skipped" >&2
    continue
  fi

  file=$(jq -c '(.files | map(select(.primary)) | .[0]) // .files[0]' <<<"$chosen")
  filename=$(jq -r .filename <<<"$file")
  case "$filename" in */* | .* | "") echo "  $label: unexpected file name '$filename', skipped" >&2; continue ;; esac

  fetch -o "$dir/mods/$filename" "$(jq -r .url <<<"$file")"
  echo "$(jq -r .hashes.sha512 <<<"$file")  $dir/mods/$filename" | sha512sum --check --quiet \
    || { rm -f "$dir/mods/$filename"; exit 1; }
  echo "  $label: $(jq -r .version_number <<<"$chosen") [$(jq -r '.loaders | join(",")' <<<"$chosen")] ($filename)"
done

echo
if [ "$side" = server ]; then
  echo "Done. Start it with: (cd $dir && ./run.sh nogui)"
else
  echo "Done. NeoForge's launcher profile: $dir/versions/neoforge-$neoforge/neoforge-$neoforge.json"
fi
