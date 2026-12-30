# Windows native clients

Use JDK 25, Git, Python 3, NumPy, Pillow, psutil and the NVIDIA driver tools.
All paths below start in the Voxy checkout, with sibling worktrees and an empty
sibling `runs` directory. Each profile name must be new. Run these commands
on an interactive desktop. A client takes focus, so leave the keyboard and
mouse alone during measurements. The profiles have no launcher credentials.
Offline authentication and Realms requests can log HTTP 401.

## Build and prepare

```powershell
$env:JAVA_HOME = 'C:\Program Files\Eclipse Adoptium\jdk-25.0.0.36-hotspot'
git fetch --all
git worktree add --detach ../reference 1db539c05e86e9d655f4ba4af1a349ef239c938f
git worktree add --detach ../paired e759e726913061a79d54d376090e69a5dc3da196
$init = (Resolve-Path tools/windows/classpath.gradle).Path
foreach ($dir in '../reference','../paired') {
    Push-Location $dir
    try {
        .\gradlew.bat -I $init writeCp build downloadAssets
        if ($LASTEXITCODE) { throw "Build failed in $dir" }
    } finally { Pop-Location }
}
Copy-Item ../paired-cp.txt ../voxy-cp.txt
Copy-Item ../paired-compile.txt ../voxy-compile.txt
$jar = (Get-ChildItem ../paired/build/libs/voxy-*.jar).FullName
Get-FileHash $jar
```

Only consume the JAR after Gradle finishes. Loom nests its dependencies late.
The runner uses the unmodified client from the Gradle Loom cache, with the
runtime libraries and Fabric Loader from each version's classpath. It packages
the test driver separately and puts the candidate JAR in the new profile's
mods directory. It requires the local asset indexes `26.3-34` and `26.4-36`.
If the Gradle cache is elsewhere, adjust its location in run.py. Retain
`inputs.json`, `console.log`, `samples.csv`, screenshots and the frozen world.
The test commands never need a launcher instance or a player save.

## Compare the same world

```powershell
python tools/windows/run.py seed --reference --vanilla
$world = '../runs/seed/saves/Parity'
python tools/windows/run.py reference-a --reference --world $world
python tools/windows/run.py reference-b --reference --world $world
python tools/windows/run.py gl --jar $jar --world $world
python tools/windows/run.py gl-policy --jar $jar --world $world --policy
python tools/windows/run.py vk --jar $jar --world $world --backend vulkan
python tools/windows/run.py vk-policy --jar $jar --world $world --backend vulkan --policy
python tools/windows/run.py cpu --jar $jar --world $world --backend gl41 --policy
python -B tools/windows/compare.py ../runs/images.json ../runs/reference-a ../runs/reference-b ../runs/gl ../runs/gl-policy ../runs/vk ../runs/vk-policy ../runs/cpu
```

The seed client uses Sodium and Fabric without Voxy. World creation is
asynchronous. Reuse the same frozen save for every run in a comparison.
Different seed preparations can generate different chunks. The comparator
requires identical starting save hashes, the same compiled driver, the same
pose, 854 × 480 screenshots, 329 → 49 → 329 loaded chunks and a completed
route. Pixel counts use strict maximum absolute RGB differences above 1
and 32. No resizing, alignment, masks or thresholds based on the candidate.

For the 26.4 upstream diagnostic only, use a **separate** worktree at
`62d5ef5d1c7b9120595c85d3d42fbd846db37a1b`, apply
[dev-probe.patch](dev-probe.patch) there, build with its wrapper and pass
its JAR to `--jar`. The patch removes two missing state manager calls.
The original GL calls remain. Treat this as a modified control.

## Shader and movement tests

```powershell
$packs = "$env:APPDATA/PrismLauncher/instances/26.4 Fabric/minecraft/shaderpacks"
foreach ($backend in 'opengl','vulkan','gl41') {
    python tools/windows/run.py "$backend-off" --backend $backend --jar $jar --world $world --iris off
    foreach ($pack in 'ComplementaryUnbound_r5.10.1.zip','ComplementaryReimagined_r5.10.1.zip','BSL_v10.1.10.zip') {
        python tools/windows/run.py "$backend-$pack" --backend $backend --jar $jar --world $world --iris "$packs/$pack"
    }
}
foreach ($backend in 'opengl','vulkan') {
    python tools/windows/run.py "$backend-switch" --backend $backend --jar $jar --world $world --iris off --tour tools/windows/switch.steps --pack "$packs/ComplementaryUnbound_r5.10.1.zip" --pack "$packs/ComplementaryReimagined_r5.10.1.zip" --pack "$packs/BSL_v10.1.10.zip"
    python tools/windows/run.py "$backend-scenes" --backend $backend --jar $jar --world $world --policy --tour tools/windows/tour.steps
    python tools/windows/run.py "$backend-flight" --backend $backend --jar $jar --world $world --tour tools/windows/flight.steps
}
python -B tools/windows/tours.py ../runs/scenes.json ../runs/opengl-scenes ../runs/vulkan-scenes
python tools/windows/run.py streaming --backend vulkan --jar $jar --world $world --tour tools/windows/stream.steps --nmt
```

The driver copies only the named ZIPs. Use `--mod PATH` for a separate
Nvidium artifact. The CPU renderer flag exercises the compatibility path
on the current driver. Neither Apple GPU behavior nor MoltenVK follows
from this result. The longer scene tour changes blocks in the disposable
copy. Keep its original input separate.

## Validation and performance

```powershell
$env:VK_LAYER_PATH = (Resolve-Path ../vk-sdk/Bin).Path
$env:VK_INSTANCE_LAYERS = 'VK_LAYER_KHRONOS_validation'
$env:VK_LAYER_ENABLES = 'VK_VALIDATION_FEATURE_ENABLE_SYNCHRONIZATION_VALIDATION_EXT'
$env:VK_LOADER_DEBUG = 'layer'
python tools/windows/run.py validate --backend vulkan --jar $jar --world $world
Select-String -Path ../runs/validate/console.log -Pattern 'Inserted device layer|Validation Error|VUID-|SYNC-HAZARD'
```

Use a fresh PowerShell process without the validation variables for timing.
The benchmark serializes profiles and waits for other Fabric clients to exit.
It brackets the two candidates with two upstream launches. The common 1024 MiB
geometry property is a request. Check the actual allocation in each log.
HotSpot Native Memory Tracking excludes allocations made directly by native
libraries. RSS and total device usage are sampled separately. Each profile
gets its own copy of the cold or populated input.

```powershell
python tools/windows/benchmark.py $world $jar bench --wait 10
python tools/windows/benchmark.py ../runs/bench-ref/saves/Parity $jar warm --warm --wait 3
```

The [case refresh](refresh.py) validates archived inputs from this workspace.
New runs must have their actual paths and hashes recorded. The archived audit
cannot be reproduced from CSVs without the referenced raw evidence.

## Additional controls

For the cross-version shoreline fixture, first run the full tour on 26.3.
Copy its completed world, excluding the Voxy cache and the session lock.
The resulting starting chunks are shared by the 26.3 repeats and both
candidate renderers. Any newly generated outer chunks can still differ.

```powershell
python tools/windows/run.py ref-tour --reference --world $world --tour tools/windows/tour.steps
python -c "import shutil; shutil.copytree('../runs/ref-tour/saves/Parity', '../runs/ocean-template', ignore=shutil.ignore_patterns('voxy','session.lock'))"
foreach ($name in 'ref-ocean','ref-b-ocean') {
    python tools/windows/run.py $name --reference --world ../runs/ocean-template --tour tools/windows/ocean.steps
}
foreach ($backend in 'opengl','vulkan') {
    python tools/windows/run.py "ocean-$backend" --backend $backend --jar $jar --world ../runs/ocean-template --tour tools/windows/ocean.steps --policy
    python -B tools/windows/tours.py "../runs/$backend-ocean.json" ../runs/ref-ocean "../runs/ocean-$backend"
}
python -B tools/windows/performance.py ../runs/performance.json bench warm
python -B tools/windows/gallery.py ../artifacts/comparisons.html
```

The timing script uses all frame intervals between login and the third
capture, including distance changes. The 1% low is the inverse of the
mean duration of the slowest 1% of frames, rounded up to a whole frame.
The startup timer begins at Fabric's loading message and ends at the
local player's login. Both events have one-second timestamp precision.
Native memory is HotSpot's committed total at JVM exit. GPU utilization and
VRAM are for the whole device and the CPU percentage sums logical cores.

The offline gallery uses the archived session names in the Windows manifests.
It embeds the original PNG bytes after checking SHA-256 and omits pairs with
different dimensions. Use a new manifest for new runs. The comparison slider
changes only the browser clipping boundary.

## Integrated package 4c553891

Use a clean worktree of `4c553891d4efeeac4c40cf08c532af470e0ca3e5` for
the candidate build in place of the earlier paired revision above. Keep the
current tools checkout separate. The Windows scripts expect sibling directories
`artifacts`, `runs`, `storage-check`, `reference` and `vk-sdk/Bin`.
Prepare the seed2 world, reference profiles and ocean template as above.
Use a fresh directory for each new run. These commands describe the integrated
sessions. Defaults in water_report.py check the original archived binaries,
session names and hashes, so separate rebuilds need their own manifest.

```powershell
$jar = (Resolve-Path ../artifacts/voxy-0.2.21-beta-4c55389.jar).Path
$ref = (Resolve-Path ../reference/build/libs/voxy-0.2.21-beta-1db539c.jar).Path
$world = '../runs/seed2/saves/Parity'
python -B tools/windows/regressions.py $jar ../audit-4c55389
python -B tools/windows/render_tests.py ../render-4c55389 $jar --reference $ref --layers ../vk-sdk/Bin
python -B tools/windows/water_verify.py $jar --packs $packs --jobs 4
foreach ($api in 'opengl','vulkan') {
    python -B tools/windows/run.py "water-$api-off" --jar $jar --backend $api --world $world --iris off
}
python -B tools/windows/run.py timed-gl --jar $jar --world $world --geometry 1024 --nmt
python -B tools/windows/run.py timed-vk --jar $jar --world $world --geometry 1024 --nmt --backend vulkan
python -B tools/windows/compare.py ../runs/timed.json ../runs/bench-ref ../runs/timed-gl ../runs/timed-vk ../runs/bench-ref2
python -B tools/windows/performance.py ../runs/timing-data.json timed
```

Use the [storage procedure](../../docs/parity/windows-storage.md) with the current
JAR for the paired, sessions, menu, gl and vk fixtures. Prefix each output name
with `integrated-`. The local experimental Nvidium client pair depends on a
separate unpublished build. Its test evidence is specific to this workstation.
The remaining checks consume the complete archived fixture set.

```powershell
python -B tools/windows/water_report.py
python -B tools/windows/explorer.py ../artifacts/cases.html
python -B tools/windows/gallery.py ../artifacts/comparisons.html
```

### Extended checks

For the integrated retest use fresh world copies from seed2. The following
profile names match water_report.py. Set $official to the 26.4 Nvidium
OpenGL JAR and $packs to the three shader ZIPs' parent folder. Use the
same Iris off and pack arguments from the switch procedure above for
water-cpu-switch with the gl41 backend.

```powershell
python -B tools/windows/run.py water-stream --backend vulkan --nmt --jar $jar --world $world --tour tools/windows/stream.steps
foreach ($api in 'opengl','vulkan') {
    foreach ($step in 'tour','flight') {
        python -B tools/windows/run.py "water-$api-$step" --jar $jar --world $world --policy --backend $api --tour "tools/windows/$step.steps"
    }
    python -B tools/windows/run.py "guard-$api" --jar $jar --world $world --policy --backend $api --verify-runtime
}
python -B tools/windows/run.py guard-ref --reference --world $world --verify-runtime
python -B tools/windows/run.py water-cpu-off --backend gl41 --iris off --world $world --jar $jar
python -B tools/windows/run.py water-nvidium --world $world --jar $jar --mod $official
```

Use integrated-redis as the output for the Redis fixture. The extended report
also checks the timed group, then joins the stream log to the nearest RSS
sample relative to the first Fabric loading message. Allow timestamp error
from process startup and log precision. Use the raw samples for peak RSS.
