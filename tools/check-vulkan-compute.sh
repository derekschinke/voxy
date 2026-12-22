#!/usr/bin/env bash
# Optional, needs a Vulkan 1.2 graphics/compute ICD and matching LWJGL natives.
# Run from the repository root with JDK 25, passing the audit kit or setting VOXY_TEST_CP.
set -euo pipefail
if [[ -n ${1:-} ]]; then
    VOXY_TEST_CP=$(python3 "$1/classpath.py")
fi
: "${VOXY_TEST_CP:?Supply a dependency classpath or the path to the extracted audit kit}"
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
find src/main/java -name '*.java' -type f > "$out/sources"
echo src/dhTest/java/me/cortex/voxy/client/core/model/ModelUploadQueueTest.java >> "$out/sources"
echo src/dhTest/java/me/cortex/voxy/client/core/vk/VulkanComputeRegression.java >> "$out/sources"
echo src/dhTest/java/me/cortex/voxy/client/core/vk/render/TraversalDiagnosticsTest.java >> "$out/sources"
echo src/dhTest/java/me/cortex/voxy/client/core/vk/render/VkCompositorRegression.java >> "$out/sources"
echo src/dhTest/java/me/cortex/voxy/client/core/vk/render/VkTerrainRegression.java >> "$out/sources"
echo src/dhTest/java/me/cortex/voxy/client/core/vk/render/VkFaceMaskRegression.java >> "$out/sources"
echo src/dhTest/java/me/cortex/voxy/client/core/vk/render/VkTerrainPolicyTest.java >> "$out/sources"
echo src/dhTest/java/me/cortex/voxy/client/iris/VulkanFrameDepthTest.java >> "$out/sources"
echo src/dhTest/java/me/cortex/voxy/client/core/vk/VulkanDepthRegression.java >> "$out/sources"
javac -J-Xmx2g --release 25 -encoding UTF-8 -proc:none -cp "$VOXY_TEST_CP" -d "$out" @"$out/sources"
args=(--enable-native-access=ALL-UNNAMED -Dvoxy.standaloneTest=true)
if [[ -n ${VOXY_VULKAN_LIBRARY:-} ]]; then args+=("-Dorg.lwjgl.vulkan.libname=$VOXY_VULKAN_LIBRARY"); fi
resources="$PWD/src/main/resources"
cd "$out"
if [[ ${VK_INSTANCE_LAYERS:-} == *VK_LAYER_KHRONOS_validation* ]]; then
    export VK_LOADER_DEBUG=layer
    if [[ $OSTYPE == darwin* && ${VOXY_VULKAN_LIBRARY:-} == /* ]]; then
        # The macOS system shell clears DYLD_LIBRARY_PATH at launch. Homebrew
        # installs the validation layer beside its Vulkan loader.
        export DYLD_LIBRARY_PATH="${VOXY_VULKAN_LIBRARY%/*}${DYLD_LIBRARY_PATH:+:$DYLD_LIBRARY_PATH}"
    fi
fi
java "${args[@]}" -cp "$out:$resources:$VOXY_TEST_CP" me.cortex.voxy.client.core.model.ModelUploadQueueTest
java "${args[@]}" -cp "$out:$resources:$VOXY_TEST_CP" me.cortex.voxy.client.core.vk.VulkanComputeRegression 2>&1 | tee run.log
if [[ ${VK_INSTANCE_LAYERS:-} == *VK_LAYER_KHRONOS_validation* ]]; then
    grep -q 'Inserted device layer "VK_LAYER_KHRONOS_validation"' run.log || {
        echo "Khronos validation was requested but its activation could not be verified" >&2
        exit 1
    }
    if grep -E 'VUID-|SYNC-HAZARD|Validation Error' run.log; then exit 1; fi
fi
