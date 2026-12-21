#!/usr/bin/env bash
# Provide separate classpaths with the matching Voxy, Minecraft, native libraries and dependencies.
set -euo pipefail
: "${VOXY_CP_263:?Set VOXY_CP_263 to the absolute upstream 26.3 classpath}"
: "${VOXY_CP_264:?Set VOXY_CP_264 to the absolute candidate 26.4 classpath}"
source_file="$(cd "$(dirname "$0")" && pwd)/StorageCompatibility.java"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
cd "$tmp"
mkdir upstream candidate seed
javac --release 25 -proc:none -cp "$VOXY_CP_263" -d upstream "$source_file"
javac --release 25 -proc:none -cp "$VOXY_CP_264" -d candidate "$source_file"
run_fixture() {
    java -Xmx1536m --enable-native-access=ALL-UNNAMED -Dvoxy.standaloneTest=true -cp "$1" StorageCompatibility "${@:2}"
}
run_fixture "upstream:$VOXY_CP_263" 26.3 write seed original.bin
cp -R seed migration
run_fixture "candidate:$VOXY_CP_264" 26.4 read migration migrated.bin
cmp original.bin migrated.bin
run_fixture "candidate:$VOXY_CP_264" 26.4 read migration reopened.bin
cmp original.bin reopened.bin
echo "PASS upstream and twice reopened candidate storage images agree ($(wc -c <original.bin) bytes)"
if [[ -n "${VOXY_REGION_263:-}" ]]; then
    # Work from a copy. The fixture should contain vanilla 26.3 inline chunks.
    cp -R "$VOXY_REGION_263" regions
    javac --release 25 -proc:none -cp "$VOXY_CP_264" -d candidate "$(dirname "$source_file")/RegionCompatibility.java"
    java -Xmx2304m --enable-native-access=ALL-UNNAMED -Dvoxy.standaloneTest=true -cp "candidate:$VOXY_CP_264" \
        me.cortex.voxy.commonImpl.importers.RegionCompatibility "$tmp/regions"
    diff -qr "$VOXY_REGION_263" regions
fi
