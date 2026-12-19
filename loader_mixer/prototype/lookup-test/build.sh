#!/usr/bin/env bash
# build.sh <out jar>: compiles the test mod against stubs with Fabric's (intermediary) names.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd); out=$1
bin=${JAVA_HOME:+$JAVA_HOME/bin/}
work=$(mktemp -d); trap 'rm -rf "$work"' EXIT
find "$here/stubs" -name '*.java' -print0 | xargs -0 "${bin}javac" --release 21 -d "$work/stubs"
"${bin}javac" --release 21 -cp "$work/stubs" -d "$work/classes" "$here/src/lookup_test/LookupTest.java"
cp "$here/fabric.mod.json" "$work/classes/"
"${bin}jar" cf "$work/out.jar" -C "$work/classes" .
mv "$work/out.jar" "$out"; echo "built $out"
