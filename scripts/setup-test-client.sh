#!/usr/bin/env bash
# Sets up a Fabric client to try prebake bake on, in the Minecraft launcher's directory layout (versions/,
# libraries/, assets/, mods/): what the launcher plus the Fabric installer would leave in a game directory.
#
#   scripts/setup-test-client.sh [dir] [minecraft-version] [loader-version]
#
# Defaults: run/client, and the latest stable Minecraft and Fabric Loader versions Fabric knows. Loader version
# "none": the vanilla client only, without Fabric or mods (scripts/setup-neoforge.sh adds NeoForge to that).
# Mods: $PREBAKE_TEST_MODS (Modrinth project slugs), default
#   "fabric-api sodium lithium ferrite-core iris immediatelyfast entityculling modmenu".
# PREBAKE_SKIP_ASSETS=1 skips the ~500 MB of sounds and languages (the game runs without them, with warnings).
#
# Everything is checked against the SHA-1 (Mojang, Fabric) or SHA-512 (Modrinth) its source publishes. Re-running
# skips files that are already there and re-downloads any that fail the check.
set -euo pipefail

dir=${1:-run/client}
mc=${2:-}
loader=${3:-}
mods=${PREBAKE_TEST_MODS:-fabric-api sodium lithium ferrite-core iris immediatelyfast entityculling modmenu}

mojang_manifest=https://piston-meta.mojang.com/mc/game/version_manifest_v2.json
mojang_resources=https://resources.download.minecraft.net
meta=https://meta.fabricmc.net/v2
modrinth=https://api.modrinth.com/v2
user_agent="prebake-test-setup"

# macOS has shasum instead of the coreutils tools.
if ! command -v sha1sum >/dev/null && command -v shasum >/dev/null; then
  sha1sum() { shasum -a 1 "$@"; }
  sha512sum() { shasum -a 512 "$@"; }
fi

for tool in curl jq sha1sum sha512sum; do
  command -v "$tool" >/dev/null || { echo "missing required tool: $tool" >&2; exit 1; }
done

fetch() { curl -fsS --retry 3 -A "$user_agent" "$@"; }

# download_all LIST: LIST has lines "sha1 url path" (sha1 "-" if unknown). Downloads the files that are missing,
# 8 at a time, then checks every file; files that fail are deleted so that a re-run fetches them again.
download_all() {
  local list=$1 config check failed
  config=$(mktemp) check=$(mktemp)

  while read -r sha1 url path; do
    [ -f "$path" ] || printf 'url = "%s"\noutput = "%s"\n' "$url" "$path" >>"$config"
    [ "$sha1" = - ] || printf '%s  %s\n' "$sha1" "$path" >>"$check"
  done <"$list"

  if [ -s "$config" ]; then
    curl -fsS --retry 3 -A "$user_agent" --create-dirs --parallel --parallel-max 8 -K "$config"
  fi

  if [ -s "$check" ] && ! failed=$(sha1sum --check --quiet "$check" 2>/dev/null); then
    echo "checksum mismatch, deleted (run again to re-download):" >&2
    sed -n 's/: FAILED.*$//p' <<<"$failed" | while IFS= read -r bad; do echo "  $bad" >&2; rm -f "$bad"; done
    rm -f "$config" "$check"
    exit 1
  fi

  rm -f "$config" "$check"
}

# The launcher's name for this OS.
case "$(uname -s)" in
  Linux) os=linux ;;
  Darwin) os=osx ;;
  MINGW* | MSYS* | CYGWIN*) os=windows ;;
  *) echo "unsupported OS: $(uname -s)" >&2; exit 1 ;;
esac

# Library entries of a version file that the launcher uses on this OS, as "sha1 url path" (artifact form).
os_libraries() {
  jq -r --arg root "$dir/libraries" --arg os "$os" '
    .libraries[]
    | select(if .rules == null then true else
        (reduce .rules[] as $r (false;
          if ($r.os == null or $r.os.name == $os) and ($r.os.arch == null) and ($r.features == null)
          then ($r.action == "allow") else . end)) end)
    | select(.downloads.artifact != null)
    | "\(.downloads.artifact.sha1) \(.downloads.artifact.url) \($root)/\(.downloads.artifact.path)"' "$1"
}

[ -n "$mc" ] || mc=$(fetch "$meta/versions/game" | jq -r '[.[] | select(.stable)][0].version')
[ -n "$loader" ] || loader=$(fetch "$meta/versions/loader" | jq -r '[.[] | select(.stable)][0].version')
profile="fabric-loader-$loader-$mc"

mkdir -p "$dir/mods" "$dir/versions/$mc"
[ "$loader" = none ] || mkdir -p "$dir/versions/$profile"
dir=$(cd "$dir" && pwd)
if [ "$loader" = none ]; then
  echo "Minecraft $mc client ($os) -> $dir"
else
  echo "Minecraft $mc client, Fabric Loader $loader ($os) -> $dir"
fi

lists=$(mktemp -d)
trap 'rm -rf "$lists"' EXIT

# Vanilla: version file, client jar, libraries.
entry=$(fetch "$mojang_manifest" | jq -c --arg v "$mc" '.versions[] | select(.id == $v)')
[ -n "$entry" ] || { echo "Mojang's version manifest has no $mc" >&2; exit 1; }
version_json="$dir/versions/$mc/$mc.json"
echo "$(jq -r .sha1 <<<"$entry") $(jq -r .url <<<"$entry") $version_json" >"$lists/version"
rm -f "$version_json" # small, and the source of every other checksum: always fresh
download_all "$lists/version"

jq -r --arg jar "$dir/versions/$mc/$mc.jar" '"\(.downloads.client.sha1) \(.downloads.client.url) \($jar)"' "$version_json" >"$lists/client"
os_libraries "$version_json" >>"$lists/client"
echo "  client jar and $(($(wc -l <"$lists/client") - 1)) libraries"
download_all "$lists/client"

# Fabric: the launcher profile the Fabric installer would write, and its libraries (Maven coordinates + repository).
if [ "$loader" != none ]; then
profile_json="$dir/versions/$profile/$profile.json"
fetch -o "$profile_json" "$meta/versions/loader/$mc/$loader/profile/json"
jq -r --arg root "$dir/libraries" '
  .libraries[]
  | (.name | split("@")) as [$coords, $ext]
  | ($coords | split(":")) as [$group, $artifact, $version, $classifier]
  | (($group | gsub("\\."; "/")) + "/" + $artifact + "/" + $version + "/" + $artifact + "-" + $version
     + (if $classifier then "-" + $classifier else "" end) + "." + ($ext // "jar")) as $path
  | "\(.sha1 // "-") \((.url // "https://maven.fabricmc.net/") | sub("/?$"; "/"))\($path) \($root)/\($path)"' "$profile_json" >"$lists/fabric"
echo "  Fabric profile $profile and $(wc -l <"$lists/fabric") libraries"
download_all "$lists/fabric"
fi

# Assets: sounds, languages and other files outside the client jar.
if [ "${PREBAKE_SKIP_ASSETS:-0}" != 1 ]; then
  index_id=$(jq -r .assetIndex.id "$version_json")
  index="$dir/assets/indexes/$index_id.json"
  jq -r --arg path "$index" '"\(.assetIndex.sha1) \(.assetIndex.url) \($path)"' "$version_json" >"$lists/index"
  download_all "$lists/index"

  jq -r --arg base "$mojang_resources" --arg root "$dir/assets/objects" '
    [.objects[].hash] | unique[] | "\(.) \($base)/\(.[0:2])/\(.) \($root)/\(.[0:2])/\(.)"' "$index" >"$lists/assets"
  echo "  $(wc -l <"$lists/assets") asset objects (index $index_id, $(jq -r '.assetIndex.totalSize / 1e6 | floor' "$version_json") MB)"
  download_all "$lists/assets"
fi

# Mods.
[ "$loader" != none ] || mods=""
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

# First-launch screens get in the way of scripted runs, and a window without focus would pause singleplayer.
if [ ! -f "$dir/options.txt" ]; then
  printf '%s\n' onboardAccessibility:false pauseOnLostFocus:false tutorialStep:none >"$dir/options.txt"
fi

[ "$loader" != none ] || { echo "Done (vanilla client, no loader)."; exit 0; }

cat <<EOF

Done. Next:
  ./gradlew jar
  java -jar build/libs/prebake.jar bake --client-dir $dir
  $dir/prebake/run-client.sh

For comparison, the same client on Knot (normal Fabric), written by the bake:
  $dir/prebake/run-client-knot.sh
EOF
