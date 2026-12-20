#!/bin/bash
# Run with bash. Requires glslangValidator and spirv-val on PATH.
set -euo pipefail
shaders="$(cd "$(dirname "$0")/../src/main/resources/assets/voxy/shaders" && pwd)"
output=$(mktemp -d)
trap 'rm -f "$output"/{raster.vert,raster.frag,vert.spv,frag.spv}; rmdir "$output"' EXIT
cd "$output"

expand_imports() {
    local line include
    while IFS= read -r line || [[ -n "$line" ]]; do
        case "$line" in
            '#import <voxy:'*)
                include="${line#*voxy:}"
                expand_imports "$shaders/${include%>}"
                ;;
            *) printf '%s\n' "$line" ;;
        esac
    done < "$1"
}

for stage in vert frag; do
    expand_imports "$shaders/lod/gl46/cull/raster.$stage" > "raster.$stage"
done

for backend in gl vk; do
    for coverage in off on; do
        for depth in normal reverse; do
            flags=(-G)
            if [[ $backend == vk ]]; then flags=(-V -DVOXY_VULKAN -DUSE_ZERO_ONE_DEPTH); fi
            if [[ $depth == reverse ]]; then flags+=(-DUSE_REVERSE_Z); fi
            if [[ $coverage == on ]]; then flags+=(-DSODIUM_COVERAGE); fi
            echo "Checking $backend with coverage $coverage and $depth depth"
            glslangValidator "${flags[@]}" --auto-map-locations -l raster.vert raster.frag
            spirv-val vert.spv
            spirv-val frag.spv
        done
    done
done
