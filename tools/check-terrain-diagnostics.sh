#!/usr/bin/env bash
# Optional GL 4.1 and Vulkan fixtures. All modes use the same compiled classes.
set -euo pipefail
if [[ -n ${1:-} ]]; then VOXY_TEST_CP=$(python3 "$1/classpath.py"); fi
: "${VOXY_TEST_CP:?Supply a dependency classpath or the path to the extracted audit kit}"
: "${OSMESA_LIB:?Supply the absolute path of the OSMesa library}"
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
find src/main/java src/dhTest/java -name '*.java' -type f > "$out/sources"
javac -J-Xmx2g --release 25 -encoding UTF-8 -proc:none -cp "$VOXY_TEST_CP" -d "$out" @"$out/sources"
args=(--enable-native-access=ALL-UNNAMED -Dvoxy.standaloneTest=true -cp "$out:$PWD/src/main/resources:$VOXY_TEST_CP")
if [[ -n ${VOXY_VULKAN_LIBRARY:-} ]]; then
    args+=("-Dorg.lwjgl.vulkan.libname=$VOXY_VULKAN_LIBRARY")
    if [[ $OSTYPE == darwin* && $VOXY_VULKAN_LIBRARY == /* ]]; then
        export DYLD_LIBRARY_PATH="${VOXY_VULKAN_LIBRARY%/*}${DYLD_LIBRARY_PATH:+:$DYLD_LIBRARY_PATH}"
    fi
fi
cd "$out"
check() {
    local file=$1 text=$2 expected=$3
    local present=false
    if grep -Fq "$text" "$file"; then present=true; fi
    if [[ $present != "$expected" ]]; then
        echo "Expected '$text' in $file = $expected" >&2
        cat "$file" >&2
        exit 1
    fi
}
matrix() {
    local labels=$1 hierarchy=$2 printf=$3
    local flags=("-Dvoxy.glDebug=$labels" "-Dvoxy.hierarchicalShaderDebug=$hierarchy" "-Dvoxy.enableShaderDebugPrintf=$printf")
    java "${args[@]}" "${flags[@]}" me.cortex.voxy.client.core.Gl41OffscreenTest "$OSMESA_LIB" > gl.log 2>&1 || { cat gl.log; exit 1; }
    java "${args[@]}" "${flags[@]}" me.cortex.voxy.client.core.vk.VulkanComputeRegression > vk.log 2>&1 || { cat vk.log; exit 1; }
    check gl.log "PASS GL diagnostics labels=$labels" true
    check gl.log 'GL 4.1 hierarchy L0-L4 selected=[1, 1, 0, 0, 0]' "$hierarchy"
    check gl.log 'voxy.enableShaderDebugPrintf unavailable' "$printf"
    check vk.log 'Vulkan hierarchy L0-L4 traversed=[1, 0, 0, 0, 0] rendered=[1, 0, 0, 0, 0]' "$hierarchy"
    check vk.log 'Vulkan shader printf Node 0, 0@[0,0,0], flags: 0, mesh: 7' "$printf"
    if [[ ${VK_INSTANCE_LAYERS:-} == *VK_LAYER_KHRONOS_validation* ]]; then
        check vk.log 'Vulkan pipeline label set for traversal debug fixture' "$labels"
        check vk.log 'PASS Vulkan synchronization validation, zero errors' true
    else
        check vk.log 'Vulkan object labels unavailable' "$labels"
    fi
    check vk.log '0 live buffers' true
    echo "PASS labels=$labels hierarchy=$hierarchy printf=$printf"
    grep -E 'PASS GL diagnostics|PASS traversal diagnostics|Vulkan hierarchy|Vulkan shader printf|GL 4.1 hierarchy' gl.log vk.log
}
matrix false false false
matrix true false false
matrix false true false
matrix false false true
matrix true true true
