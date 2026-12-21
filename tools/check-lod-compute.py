#!/usr/bin/env python3
"""Compile the GL and Vulkan traversal, command generation and sorting shaders."""
from pathlib import Path
import re
import subprocess
import tempfile

SHADERS = Path(__file__).resolve().parents[1] / "src/main/resources/assets/voxy/shaders"


def expand(path):
    source = (SHADERS / path).read_text()
    return re.sub(r"^#import <voxy:([^>]+)>", lambda m: expand(m[1]), source, flags=re.M)


def validate(target, path, *, folder="lod", reverse=True, **defines):
    source = re.sub(r"printf\s*\([^;]*?\)\s*;", "", expand(folder + "/" + path), flags=re.S)
    if target == "vk":
        defines.update(VOXY_VULKAN=1, USE_ZERO_ONE_DEPTH=1)
        if reverse:
            defines.update(USE_REVERSE_Z=1)
    with tempfile.TemporaryDirectory() as scratch:
        shader = Path(scratch) / "test.comp"
        shader.write_text(source)
        environment = ["--target-env", "vulkan1.2"] if target == "vk" and folder != "lod" else []
        subprocess.run(["glslangValidator", "-V" if target == "vk" else "-G", *environment,
                        *[f"-D{k}={v}" for k, v in defines.items()], "test.comp"], cwd=scratch, check=True)
        subprocess.run(["spirv-val", *environment, "comp.spv"], cwd=scratch, check=True)
    if folder == "hiz/vk":
        print("PASS", target, folder + "/" + path, "reversed" if reverse else "forward")
    elif folder == "util/prefixsum":
        print("PASS", target, folder + "/" + path, "threads", 128 if "VOXY_SCAN_128" in defines else 256)
    else:
        group = f" threads {1 << defines['LOCAL_SIZE_BITS']}" if "LOCAL_SIZE_BITS" in defines else ""
        print("PASS", target, path + group, "statistics", "on" if "HAS_STATISTICS" in defines else "off")


for backend in ("gl", "vk"):
    validate(backend, "gl46/prep.comp", CUBE_FIRST_INDEX=399360 * 6 * (2 if backend == "vk" else 4))
    validate(backend, "gl46/buildtranslucents.comp", TRANSLUCENT_DISTANCE_BUFFER_BINDING=5,
             TRANSLUCENT_OFFSET=400000, TRANSLUCENT_WRITE_BASE=1024)
    for stats in (False, True):
        validate(backend, "gl46/cmdgen.comp", TRANSLUCENT_DISTANCE_BUFFER_BINDING=7, TEMPORAL_OFFSET=500000,
                 TRANSLUCENT_OFFSET=400000, TRANSLUCENT_WRITE_BASE=1024,
                 **(dict(HAS_STATISTICS=1, STATISTICS_BUFFER_BINDING=8, VOXY_WATER_IN_OPAQUE=1) if stats else {}))
        for bits in ((5, 6) if backend == "vk" else (5,)):
            validate(backend, "hierarchical/traversal_dev.comp", MAX_ITERATIONS=5, LOCAL_SIZE_BITS=bits,
                     MAX_REQUEST_QUEUE_SIZE=50, HIZ_BINDING=0, SCENE_UNIFORM_BINDING=1, REQUEST_QUEUE_BINDING=2,
                     RENDER_QUEUE_BINDING=3, NODE_DATA_BINDING=4, NODE_QUEUE_INDEX_BINDING=0,
                     NODE_QUEUE_META_BINDING=5, NODE_QUEUE_SOURCE_BINDING=6, NODE_QUEUE_SINK_BINDING=7,
                     RENDER_TRACKER_BINDING=8, **(dict(HAS_STATISTICS=1, STATISTICS_BUFFER_BINDING=9) if stats else {}))

for backend in ("gl", "vk"):
    validate(backend, "simple.comp", folder="util/prefixsum", IO_BUFFER=0)
validate("vk", "simple.comp", folder="util/prefixsum", IO_BUFFER=0, VOXY_SCAN_128=1)
validate("vk", "inital3_vk.comp", folder="util/prefixsum", IO_BUFFER=0)
for reverse in (False, True):
    validate("vk", "hiz_subgroup.comp", folder="hiz/vk", reverse=reverse)
