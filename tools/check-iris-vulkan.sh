#!/bin/bash
# Run with bash. Optionally pass logs from the Vulkan shader switching test.
set -euo pipefail
shaders="$(cd "$(dirname "$0")/../src/main/resources/assets/voxy/shaders/post" && pwd)"
module=$(mktemp)
trap 'rm -f "$module"' EXIT
for shader in iris_depth.comp; do
    glslangValidator -V "$shaders/$shader" -o "$module"
    spirv-val "$module"
done

for log in "$@"; do
    echo "Checking $log"
    awk '
        /Using graphics backend Vulkan/ {vulkan=1}
        /\[ShaderCheck\] Applying|Creating pipeline for dimension/ {terrain=water=early=0}
        /Voxy Vulkan terrain is using the Iris pack lighting shader/ {terrain=1}
        /Voxy Vulkan water uses Iris pack lighting/ {water=1}
        /supplied Iris colour, material and both depths before deferred shading/ {early=1}
        /\[ShaderCheck\] Verified .*active=true/ {
            if (!terrain || !water || !early) {
                print "Missing terrain, water or depth after a pipeline change at line", NR
                failed=1
            }
            checks++
        }
        /afterIris=0 beforeDeferred=[1-9]/ {recorded=1}
        /NOT one frame per image|afterIris=[1-9]|could not prepare Iris terrain|\/(ERROR|FATAL)\]/ {
            print "Unexpected render path or game error at line", NR
            failed=1
        }
        /Test finished. Quitting the game./ {finished=1}
        END {
            if (!vulkan || !recorded || !checks || !finished) {
                print "Missing Vulkan, frame counts, shader checks or clean shutdown"
                failed=1
            }
            if (failed) exit 1
            print checks, "active shader checks passed"
        }
    ' "$log"
done
