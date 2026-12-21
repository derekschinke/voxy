#!/usr/bin/env bash
# Pass absolute classpaths, including the two Voxy artifacts and matching game libraries.
set -euo pipefail
: "${VOXY_CP_263:?Set VOXY_CP_263 to the upstream Minecraft 26.3 classpath}"
: "${VOXY_CP_264:?Set VOXY_CP_264 to the candidate Minecraft 26.4 classpath}"
fixture="$(cd "$(dirname "$0")" && pwd)/ModelParity.java"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
cd "$tmp"
mkdir upstream candidate
javac --release 25 -proc:none -cp "$VOXY_CP_263" -d upstream "$fixture"
javac --release 25 -proc:none -cp "$VOXY_CP_264" -d candidate "$fixture"
run_model_check() {
    local classes="$1" version="$2" mode="$3"
    shift 3
    java -Xmx768m --enable-native-access=ALL-UNNAMED -Dvoxy.standaloneTest=true "$@" -cp "$classes" ModelParity "$version" "$mode"
}
run_model_check "upstream:$VOXY_CP_263" 26.3 reference-winner
fork="candidate:$VOXY_CP_264"
run_model_check "$fork" 26.4 candidate
cmp reference-winner.model candidate.model
cmp reference-winner.selection candidate.selection
run_model_check "$fork" 26.4 candidate-winner -Dvoxy.upstreamMipLight=true
cmp reference-winner.raw candidate-winner.raw
run_model_check "$fork" 26.4 preset-winner -Dvoxy.upstreamRendering=true
cmp reference-winner.raw preset-winner.raw
cmp reference-winner.selection preset-winner.selection
run_model_check "$fork" 26.4 preset-override -Dvoxy.upstreamRendering=true -Dvoxy.upstreamMipLight=false
cmp candidate.raw preset-override.raw
run_model_check "$fork" 26.4 fluid -Dvoxy.waterFirstMip=true
run_model_check "$fork" 26.4 fluid-winner -Dvoxy.waterFirstMip=true -Dvoxy.upstreamMipLight=true
cmp fluid.selection fluid-winner.selection
for mode in candidate candidate-winner preset-winner preset-override fluid fluid-winner; do
    cmp reference-winner.common "$mode.common"
done
echo 'PASS packed fields and all-air agree in every mode. Default selection, legacy model output and optional winner-light bytes match upstream.'
