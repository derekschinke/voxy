"""Check packaged Voxy renderers with JDK 25. Writes logs and raw comparison data outside Git."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess

repo = Path(__file__).resolve().parents[2]
root = repo.parent
java = Path(os.environ["JAVA_HOME"]) / "bin"
parser = argparse.ArgumentParser()
parser.add_argument("output", type=Path)
parser.add_argument("candidate", type=Path)
parser.add_argument("--reference", type=Path, help="26.3 JAR, enables paired model and light tests")
parser.add_argument("--layers", type=Path, help="Directory containing VkLayer_khronos_validation.json")
parser.add_argument("--gpu", default="NVIDIA GeForce RTX 5090")
parser.add_argument("--no-vulkan", action="store_true")
args = parser.parse_args()
out = args.output.resolve()
out.mkdir(parents=True)
manifest = {"packages": {}, "logs": {}, "matched": {}}


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def run(name, command, env=None):
    log = out / (name + ".log")
    with log.open("wb") as stream:
        subprocess.run(command, check=True, cwd=out, env=env, stdout=stream, stderr=subprocess.STDOUT)
    data = log.read_text(encoding="utf-8", errors="replace")
    results = [line[line.index("PASS "):] for line in data.splitlines() if "PASS " in line]
    print(name, *results, sep="\n", flush=True)
    manifest["logs"][log.name] = {"sha256": digest(log), "results": results}
    return data


def compile_tests(name, jar, sources):
    classes = out / name
    classes.mkdir()
    # Exclude Gradle's main classes and resources. Only the JAR provides the mod.
    jars = [Path(f) for f in (root / (name + "-cp.txt")).read_text().strip().split(os.pathsep)
            if f.endswith(".jar") and Path(f).is_file()]
    cp = os.pathsep.join(p.resolve().as_posix() for p in (classes, jar, *jars))
    argfile = out / (name + ".args")
    argfile.write_text('-cp "' + cp + '"', encoding="utf-8")
    manifest["packages"][name] = {"file": jar.name, "sha256": digest(jar)}
    run("compile-" + name, [java / "javac", "--release", "25", "-proc:none", "-encoding", "UTF-8",
                           "-d", classes, "@" + argfile.name, *sources])
    return [java / "java", "-Xmx1g", "--enable-native-access=ALL-UNNAMED", "-Dvoxy.standaloneTest=true",
            "@" + argfile.name]


def compare(a, b):
    first = digest(out / a)
    if first != digest(out / b):
        raise AssertionError(f"{a} differs from {b}")
    manifest["matched"][a + " = " + b] = first


model = repo / "tools/ModelParity.java"
tests = repo / "src/dhTest/java/me/cortex/voxy"
sources = [model, tests / "common/RenderingPolicyTest.java",
           tests / "client/core/model/bakery/ProjectedCutoutTest.java"]
if not args.no_vulkan:
    sources.extend(sorted((tests / "client/core/vk").rglob("*.java")))
    sources.append(tests / "client/core/rendering/hierachical/CaptureWorkTest.java")
    sources.append(tests / "client/iris/VulkanFrameDepthTest.java")
candidate = compile_tests("voxy", args.candidate, sources)
run("policy", candidate + ["me.cortex.voxy.common.RenderingPolicyTest"])
run("cutout", candidate + ["me.cortex.voxy.client.core.model.bakery.ProjectedCutoutTest"])

if not args.no_vulkan:
    env = os.environ.copy()
    if args.layers:
        env.update(VK_LAYER_PATH=str(args.layers.resolve()), VK_INSTANCE_LAYERS="VK_LAYER_KHRONOS_validation",
                   VK_LOADER_DEBUG="layer")
    for name, flags in (("default", []), ("subgroup", ["-Dvoxy.vkSubgroupScan=true",
                                                      "-Dvoxy.vkTraversal64=true", "-Dvoxy.hizSubgroup=true"])):
        log = run("vulkan-" + name, candidate + flags + ["me.cortex.voxy.client.core.vk.VulkanComputeRegression"], env)
        required = ["adopted Minecraft device: " + args.gpu, "PASS 4 contexts, 512 queue dispatches",
                    "4 draw batches, 0 live buffers"]
        if flags:
            required.extend(["traversalThreads=64", "bucket scan SUBGROUP", "6 subgroup builds"])
        if args.layers:
            required.extend(['Inserted device layer "VK_LAYER_KHRONOS_validation"',
                             "PASS Vulkan synchronization validation, zero errors"])
        if re.search(r"VUID-|SYNC-HAZARD|Validation Error|^SKIP ", log, re.M):
            raise AssertionError("Validation error or unsupported test in " + name)
        for token in required:
            if token not in log:
                raise AssertionError("Missing " + token)
        if log.count("PASS dynamic rendering clear") != 4:
            raise AssertionError("Expected four dynamic rendering checks")

if args.reference:
    reference = compile_tests("reference", args.reference, [model])
    run("reference-winner", reference + ["ModelParity", "26.3", "reference-winner"])
    modes = {"candidate": [], "candidate-winner": ["upstreamMipLight=true"],
             "preset-winner": ["upstreamRendering=true"],
             "preset-override": ["upstreamRendering=true", "upstreamMipLight=false"],
             "fluid": ["waterFirstMip=true"], "fluid-winner": ["waterFirstMip=true", "upstreamMipLight=true"]}
    for mode, options in modes.items():
        run(mode, candidate + ["-Dvoxy." + option for option in options] + ["ModelParity", "26.4", mode])
        compare("reference-winner.common", mode + ".common")
    for suffix in ("model", "selection"):
        compare("reference-winner." + suffix, "candidate." + suffix)
    for mode in ("candidate-winner", "preset-winner"):
        compare("reference-winner.raw", mode + ".raw")
    compare("reference-winner.selection", "preset-winner.selection")
    compare("candidate.raw", "preset-override.raw")
    compare("fluid.selection", "fluid-winner.selection")
    manifest["default_light_sha256"] = digest(out / "candidate.raw")

(out / "results.json").write_text(json.dumps(manifest, indent=2) + "\n")
