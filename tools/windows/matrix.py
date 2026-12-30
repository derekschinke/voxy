"""Reassess the pinned Windows build. Run from a checkout with both upstream commits."""
import argparse
import collections
import csv
import hashlib
import io
import itertools
import json
import os
from pathlib import Path
import re
import subprocess
import struct
import sys
import tempfile
import zipfile

repo = Path(__file__).resolve().parents[2]
docs = repo / "docs/parity"
water_revision = "4c553891d4efeeac4c40cf08c532af470e0ca3e5"
base = "1db539c05e86e9d655f4ba4af1a349ef239c938f"
dev = "62d5ef5d1c7b9120595c85d3d42fbd846db37a1b"
previous = "df8553b50760d0c166d8731fa8f7999c4b807516"
ao_build = "3ad2709d46cb89a30fe59bd82d2af7d29a04945e3a4c434d1da7a0cb8f2ae974"
java = "src/main/java/me/cortex/voxy/"
resources = "src/main/resources/"
devices = ("desktop-gl", "apple-gl41", "native-vulkan", "moltenvk")
states = ("absent", "off", "active")
pending = "Implemented but unverified"
partial = "Partially equivalent"
blocked = "Blocked by specific external dependency"
na = "Not applicable"
failed = "Failed verification"
equivalent = "Verified equivalent"
improved = "Verified improvement"


def require(ok, message):
    if not ok:
        raise SystemExit(message)


def sha(data):
    return hashlib.sha256(data).hexdigest()


def git(*cmd):
    return subprocess.check_output(["git", *cmd], cwd=repo)


def tree(rev):
    with zipfile.ZipFile(io.BytesIO(git("archive", "--format=zip", rev, "src/main", "gradle.properties",
                                        "build.gradle"))) as archive:
        files = {}
        for name in archive.namelist():
            if not name.endswith("/"):
                raw = archive.read(name)
                files[name] = raw if b"\0" in raw else raw.replace(b"\r\n", b"\n")
        return files


def artifact(path):
    with zipfile.ZipFile(path) as archive:
        require(archive.testzip() is None, "Corrupt JAR")
        descriptor = json.loads(archive.read("fabric.mod.json"))
        revision = descriptor["custom"]["commit"]
        require(descriptor["id"] == "voxy" and re.fullmatch("[0-9a-f]{40}", revision), "Wrong mod or revision")
        require(git("rev-parse", "--verify", revision + "^{commit}").decode().strip() == revision, revision)
        return revision, sha(path.read_bytes())


def table(header, rows):
    output = io.StringIO(newline="")
    writer = csv.writer(output, lineterminator="\n")
    writer.writerow(header)
    writer.writerows(rows)
    return output.getvalue()


def surface(files):
    values = collections.defaultdict(list)
    for path, content in files.items():
        if path.endswith(".java"):
            for n, line in enumerate(content.decode().splitlines(), 1):
                code = line.split("//")[0]
                for name in re.findall(r'(?:(?:getProperty|getBoolean|getInteger|getLong|getFloat)\(\s*|String PROPERTY = )"(voxy\.\w+)"', code):
                    values["system property", name].append(f"{path}#L{n}")
                for name in re.findall(r'isVerificationFlagOn\("(\w+)"', code):
                    values["system property", "voxy." + name].append(f"{path}#L{n}")
                if path.endswith("/VoxyConfig.java"):
                    m = re.fullmatch(r'    public (boolean|int|float|String) (\w+)([^;()]*(?:=[^;]*)?);', code.rstrip())
                    if m:
                        values["setting", m[2]].append(m[1] + m[3])
                for kind, word in re.findall(r'ClientCommands\.(literal|argument)\("([^"]+)"', code):
                    values["command " + kind, word].append(path)
        if path.endswith(".mixins.json"):
            cfg = json.loads(content)
            for group in ("mixins", "client", "server"):
                for name in cfg.get(group, []):
                    cls = cfg["package"] + "." + name
                    values["mixin", cls].append(group)
                    require("src/main/java/" + cls.replace(".", "/") + ".java" in files, "Missing " + cls)
        if path.endswith("voxy.accesswidener"):
            for line in content.decode().splitlines():
                if line.startswith(("accessible ", "extendable ", "mutable ")):
                    values["access", line].append("yes")
        if path == "gradle.properties":
            for key, value in re.findall(r'^(?!#)([\w.]+)\s*=[ \t]*(.*)$', content.decode(), re.M):
                values["gradle", key].append(value.strip() or "(blank)")
        if path == resources + "fabric.mod.json":
            config = json.loads(content)
            for group in ("depends", "breaks", "entrypoints"):
                for name, value in config[group].items():
                    values[group, name].append(json.dumps(value))
        if path == resources + "assets/voxy/lang/en_us.json":
            for name, value in json.loads(content).items():
                values["translation", name].append(value)
    return {k: " ".join(sorted(v)) for k, v in values.items()}


def tests(candidate, reference, originals):
    # Compile the unmodified arithmetic methods in isolation. The rest of dev
    # cannot compile against the 26.4 GlStateManager. Never treat this as a game run.
    with tempfile.TemporaryDirectory() as temp:
        tmp = Path(temp)
        jdk = Path(os.environ["JAVA_HOME"]) / "bin"
        src = ""
        for label, files in zip(("Old", "New"), originals):
            world = files[java + "common/world/WorldEngine.java"].decode()
            methods = world[world.index("    public static long getWorldSectionId"):world.index("    public static String pprintPos")]
            src += "class " + label + " {\n" + methods + "}\n"
        fixture = tmp / "KeyReference.java"
        fixture.write_text(src, encoding="utf-8")
        cp = [candidate.resolve(), tmp]
        cp += [Path(x) for x in (repo.parent / "voxy-cp.txt").read_text().strip().split(os.pathsep)
               if x.endswith(".jar") and Path(x).is_file()]
        require(not any(p.name.startswith("voxy-") for p in cp[2:]), "Shadowed classpath")
        (tmp / "cp.args").write_text('-cp "' + os.pathsep.join(p.as_posix() for p in cp) + '"', encoding="utf-8")
        subprocess.run([jdk / "javac", "--release", "25", "-proc:none", "@cp.args", "-d", tmp, fixture,
                        repo / "tools/windows/SectionKeys.java", repo / "tools/CheckClientAbi.java"], cwd=tmp, check=True)
        result = subprocess.run([jdk / "java", "@cp.args", "SectionKeys"], cwd=tmp, check=True,
                                capture_output=True, text=True)
        require(result.stdout.startswith("PASS"), result.stderr + result.stdout)
        abi = subprocess.run([jdk / "java", "-cp", tmp, "CheckClientAbi", reference.resolve(), candidate.resolve()],
                             cwd=tmp, check=True, capture_output=True, text=True)
        return result.stdout.strip(), abi.stderr.strip(), abi.stdout


# Every changed upstream file is assigned to concrete checks, including files
# whose replacement has another name in the port.
delta = {
    "gradle.properties": ("bu01 bu02 bu03 bu04 bu05 in34 in35", "26.4, Loader 0.20.1, API 0.169.2, Sodium 0.9.4, Mod Menu rc.1 and Lithium 0.27.0", "Same game and Loader, newer Fabric API and Loom. Iris 1.12.4 replaces the incompatible 26.3 compile pin."),
    "DebugEntries.java": ("co32 co34 in47", "ResourceKey fields, WritableRegistry registration and priority version line", "Priority line and dual GPU_DEBUG descriptors. Java source callers use GPU_DEBUG_KEY for ResourceKey."),
    "VoxyClient.java": ("in01 co32", "Register during debug registry bootstrap", "Register during Fabric client initialization while registry is open."),
    "VoxyClientInstance.java": ("in13 in14 in17", "Supply key and dimension to storage", "Supply both. upstreamWorldPaths opts into seedless subdirectories when no alias or override applies."),
    "VoxyCommands.java": ("co22", "Match substrings following dot, underscore or slash", "Includes dotted names and shared path checks."),
    "VoxyDebugScreenEntry.java": ("co33", "Titled instance and renderer groups", "Both titles restored."),
    "VoxyRenderSystem.java": ("re10 in03", "Per-device GL state with two calls absent from Minecraft 26.4", "GlState unwraps the frontend. Separate Vulkan path. Reference cannot compile those GL calls."),
    "ModelStore.java": ("mo02 mo13", "Sampler maximum set to mip count", "Clamp to last valid level at count minus one."),
    "ReuseVertexConsumer.java": ("mo05 mo22 mo28", "Use default metadata for materialless quads", "Accept absent material and preserve fallback metadata."),
    "SoftwareModelTextureBakery.java": ("mo02 mo28 mo29", "TextureResources and offset fluid quads", "Read atlas by backend and translate fluid vertices."),
    "GpuDeviceAccessor.java": ("bu07 in03 in47", "Accessor to FrontendGpuDevice.backend", "MixinFrontendGpuDevice provides the same access under a different class name."),
    "MixinClientLevel.java": ("in05 da38", "Remove debug flag and seed from constructor hook", "26.4 signature. Integrated worlds can still supply a local seed."),
    "MixinDebugScreenEntries.java": ("bu07 co32", "Inject registration at bootstrap tail", "Client initializer registers entries instead. No second registration."),
    "MixinDebugScreenEntryList.java": ("co32 co34", "ResourceKey status lookup and version visibility", "Version is added on visible overlays. Registry lookup forwards to GPU timer."),
    "MixinFogRenderer.java": ("re43 re44", "Receive boss fog boolean", "Hook includes thickFog and additional dimension controls."),
    "MixinMinecraft.java": ("re01 re02", "Reject Vulkan at device creation", "Permit Vulkan and retain OpenGL fallback."),
    "MixinDefaultChunkRenderer.java": ("in28 re04", "Pass hasWaterMask to Sodium begin", "Forward mask to Sodium in the override path."),
    "ConfigBuildCtx.java": ("in21 da18 da30", "New world_dimension and world_key tokens", "Expose both tokens and guard storage scope."),
    "RocksDBStorageBackend.java": ("da23", "Identity storage keys. Dead swizzle implementation disabled", "Remove dead swizzle. Serializer selects key layout before database access."),
    "CpuLayout.java": ("da43 da44", "Use oshi.ffm.SystemInfo", "Compare CPU discovery and processor groups against the target OS."),
    "WorldEngine.java": ("da03 re11", "Packed Y expands from 8 to 12 signed bits", "26.4 CPU layout. Version constant bumped to 2. Old paths translate keys and payload headers."),
    "WorldIdentifier.java": ("in12 in13 in14 in15 in17 in47", "No biome seed. Directory named by dimension and level key", "Two constructors. Seeded paths remain default. Select upstreamWorldPaths for modern layout."),
    "WorldImporter.java": ("da51 da53 da54", "Lowercase status and support NOISE_BIOMES", "Accept upgraded and modern sections including noise biomes. Test tall sections."),
    "MixinWorld.java": ("in12 da38", "Remove seed argument from level hook", "Retain optional local identity in addition to seedless paths."),
    "pos_util.glsl": ("da03 mo20 mo21 re11", "Decode all 64 position bits", "Use upstream decoder. Move high translucent counts to three spare pointer bits."),
    "client.voxy.mixins.json": ("bu07", "Register device and debug accessors", "Alternative device accessor and Fabric registration."),
    "voxy.accesswidener": ("bu09", "Expose GlTexture and GlDevice", "Use accessors instead of requiring both concrete GL classes to be public."),
}

def read_csv(name):
    with (docs / name).open(encoding="utf-8", newline="") as stream:
        return list(csv.DictReader(stream))


def run_audit(args):
    revision, digest = artifact(args.jar)
    out = docs / ("windows-water" if revision == water_revision else "windows")
    ref, ref_hash = artifact(args.reference)
    require(ref == base, "Use an unmodified original 26.3 package")
    old, new, port = map(tree, (base, dev, revision))
    surfaces = [surface(f) for f in (old, new, port)]
    names = sorted(set().union(*surfaces))
    require({x["name"] for x in read_csv("current-properties.csv") if x["upstream"] == "True"} <=
            {name for kind, name in surfaces[0] if kind == "system property"}, "Incomplete property scan")
    files = {"surface.csv": table(["Kind", "Name", "26.3", "26.4 dev", "Port"],
             [(*key, *(s.get(key, "") for s in surfaces)) for key in names])}

    changed = sorted(k for k in old.keys() | new.keys() if old.get(k) != new.get(k))
    require({Path(p).name for p in changed} == delta.keys() and len(changed) == len(delta), "Unmapped dev change")
    files["upstream.csv"] = table(["Path", "IDs", "Upstream change", "Port review"],
                                  [(p, *delta[Path(p).name]) for p in changed])
    features = json.loads((docs / "register.json").read_bytes())["assessments"]
    cases = read_csv("current-cases.csv")
    keys = [(r["ID"], r["Renderer"], r["Iris"]) for r in cases]
    require(len(features) == 333 and len(keys) == 3996 and set(keys) ==
            set(itertools.product(features, devices, states)), "Incomplete renderer grid")
    changes = collections.defaultdict(list)
    for path in changed:
        ids, _, _ = delta[Path(path).name]
        for name in ids.split():
            require(name in features, name)
            changes[name].append(path)
    key_result, abi, files["abi.tsv"] = tests(args.jar, args.reference, (old, new))
    evidence = {"revision": revision, "sha256": digest, "original": ref, "original_sha256": ref_hash,
                "dev": dev, "tests": {"keys": key_result, "abi": abi}, "routes": {}}
    scoped = {"da03": ("keys", key_result + ". GPU position decoding still requires native coverage."),
              "in47": ("abi", abi + ". Generic types, changed constants and external consumers need separate checks.")}
    vk = {}
    routes = collections.defaultdict(list)
    tours = collections.defaultdict(list)
    streams = collections.defaultdict(list)
    flights = collections.defaultdict(list)
    oceans = collections.defaultdict(list)
    validated = collections.defaultdict(list)
    draws = collections.defaultdict(list)
    switches = collections.defaultdict(list)
    commands = collections.defaultdict(list)
    overrides = collections.defaultdict(list)
    guarded = collections.defaultdict(list)
    nvidium = collections.defaultdict(list)
    with zipfile.ZipFile(args.jar) as archive:
        meta = json.loads(archive.read("fabric.mod.json"))
        require("26.4" in str(meta["depends"]["minecraft"]) and "0.9.4" in str(meta["depends"]["sodium"]),
                "Wrong packaged dependencies")
        evidence["package"] = {"depends": meta["depends"], "breaks": meta["breaks"],
                               "nested": {item["file"]: sha(archive.read(item["file"])) for item in meta["jars"]}}
    locales = []
    for path in (args.reference, args.jar):
        with zipfile.ZipFile(path) as archive:
            locales.append({k: json.loads(archive.read(k)) for k in archive.namelist()
                            if k.startswith("assets/voxy/lang/") and k.endswith(".json")})
    require(locales[0] and all(locales[1].get(k, {}).items() >= v.items() for k, v in locales[0].items()),
            "Missing or changed translation")
    counts = [sum(len(v) for v in package.values()) for package in locales]
    evidence["tests"]["locale"] = f"All {counts[0]} packaged 26.3 translations match. Port contains {counts[1]}."
    scoped["co17"] = ("locale", evidence["tests"]["locale"] + " UI layout remains unmeasured.")
    regression = json.loads((args.regressions / "results.json").read_bytes())
    require(regression["revision"] == revision and regression["sha256"] == digest, "Regression JAR mismatch")
    suites = dict(re.findall(r"^regressionTest\('([\w]+)', '([.\w]+)'\)", port["build.gradle"].decode(), re.M))
    require(suites.keys() == regression["tests"].keys() and len(suites) >= 31, "Unmatched packages or suites")
    for suite, name in suites.items():
        run = regression["tests"][suite]
        require(name == run["class"] and run["exit"] == 0 and
                sha((args.regressions / (suite + ".log")).read_bytes()) == run["sha256"], suite)
        evidence["tests"][name] = run
    evidence["regressions"] = {k: v for k, v in regression.items() if k != "tests"}
    for ids, suite, note in (
            ("bu16", "regressions", "Every registered standalone regression ran against the packaged JAR."),
            ("da45", "common.util.MemoryCopyTest", "Native and array copy regression passed."),
            ("da09 x05", "common.voxelization.BiomeSamplingTest", "Final-resolution and noise biome fixtures passed."),
            ("da16 da17", "common.world.SaveRaceTest", "Concurrent save and acquisition fixture passed."),
            ("da07 da08 in35", "commonImpl.importers.WorldImportTest", "13 vanilla and eight Lithium palettes tested, 4,096 checks each."),
            ("da01 da02 da14 da21 da35 da37 da50 da55 da56 da57 da58 da59 da60 da61 da62 da63 da64 da65 x10",
             "commonImpl.importers.WorldImportTest", "Isolated import suite covered world lifetime, ingestion, migration, Anvil, six DH format/codec pairs and reopen."),
            ("da48 x11", "commonImpl.importers.ImportLifecycleTest", "Cancellation, overlap and out-of-range coordinate checks passed."),
            ("co16 da18 da19 x06", "common.StorageConfigTest", "Malformed storage file preservation and nested serializer validation passed."),
            ("re17 re18", "client.core.rendering.hierachical.ChildUpdateTest", "Hierarchy child mask regression passed."),
            ("re19", "client.core.rendering.hierachical.DuplicateRequestTest", "Duplicate request regression passed."),
            ("re15 re16", "client.core.rendering.hierachical.EmptyNodeTest", "Worker admission and failed section retry checks passed."),
            ("re20 re21 x12", "client.core.rendering.section.geometry.SparseGeometryTest", "12,000 allocator operations with capacity rejections. Physical sparse residency needs profiling."),
            ("re22 x01", "client.core.rendering.TransferRangeTest", "Transfer overflow, boundary and alignment checks passed."),
            ("mo01 mo03", "client.core.model.ModelUploadQueueTest", "8,192 queued models with ordered delivery and release."),
            ("mo04 mo06 mo13 mo14 mo15 mo32 mo33", "client.core.model.ModelIdentityTest", "Model, alpha, sort, depth and fluid fixtures passed. Compare rendered pixels separately."),
            ("mo05 mo28", "client.core.model.bakery.ProjectedCutoutTest", "Materialless quad flags and fluid offsets passed."),
            ("mo36 co55", "client.core.rendering.building.FlatWaterRegressionTest", "Flat water bookkeeping tests passed."),
            ("in46", "client.core.LegacyGlAccessTest", "Six legacy GL descriptors and backend separation tested."),
            ("co02 co04 co05 co06 co07 co08 co09 co10 co11 co12 co13 co14 co15", "client.config.ConfigRegressionTest",
             "Settings round trips, six malformed file backups, slider, modes and default bounds passed."),
            ("co03", "client.config.ConfigRegressionTest",
             "Menu reset policy tested directly, including factory reset distance 16. Live bindings require a separate run."),
            ("co22", "client.CommandSuggestionsTest", "Dotted, quoted and nested path completion tests passed."),
            ("in13 in17 in19 in21 da30", "client.WorldIdentityTest", "Seeded and seedless templates and alias isolation passed."),
            ("da43 da44", "common.util.cpu.CpuLayoutTest", "Native Windows topology and synthetic Linux fixtures passed."),
            ("co35 in02 in04 in36 in37", "client.ClientIntegrationTest", "Lock, mixin selection and replay metadata checks passed."),
            ("mo21", "client.core.rendering.building.MeshCapacityTest", "30 dense metadata layouts and index ranges passed."),
            ("da15 da22 da26 da27 da28 da31 da32", "common.world.StorageRoundTripTest",
             "In-memory, compression, fragmentation, read-through and failed read fixtures passed.")):
        require(suite in evidence["tests"] or suite == "regressions", suite)
        for name in ids.split():
            scoped[name] = (suite, note)
    for path in args.route:
        inputs = json.loads((path / "inputs.json").read_bytes())
        blobs = {name.replace(chr(92), "/"): value for name, value in inputs["files"].items()}
        log = (path / "console.log").read_text(encoding="utf-8", errors="replace")
        mods = [name for name in blobs if name.startswith("mods/voxy-")]
        require(len(mods) == 1 and blobs[mods[0]] == digest and sha((path / mods[0]).read_bytes()) == digest,
                f"{path} used another build")
        for name in blobs:
            if re.fullmatch("mods/[^/]+[.]jar", name):
                require(sha((path / name).read_bytes()) == blobs[name], f"Changed {name}")
        require("Instance shutdown" in log and "Using graphics device: NVIDIA GeForce RTX 5090" in log and
                "Loading Minecraft 26.4 with Fabric Loader 0.20.1" in log and "- sodium 0.9.4+mc26.4" in log and
                "- fabric-api 0.169.3+26.4" in log and not (path / "crash-reports").exists(), f"Wrong client {path}")
        tour = "tour.steps" in blobs
        switching = False
        streaming = False
        flying = False
        ocean = False
        if tour:
            require(sha((path / "tour.steps").read_bytes()) == blobs["tour.steps"], "Tour inputs changed")
            events = dict(re.findall(r"TOUR (\w+) (ResourceKey.*)", log))
            expected = [line.split()[0] for line in (path / "tour.steps").read_text().splitlines() if not line.startswith("- ")]
            require(list(events) == expected and "TOUR finished" in log, f"Incomplete tour {path}")
            switching = "disabled" in events
            streaming = "regrown" in events
            flying = "flight" in events
            ocean = "submerged" in events
            if switching:
                requested = re.findall(r"^\w+ \d+ pack (.+)$", (path / "tour.steps").read_text(), re.M)
                observed = re.findall(r"PACK (.+?) active=(true|false)", log)
                require(len(observed) >= 5 and observed == [(name, str(name != "off").lower()) for name in requested],
                        f"Pack switching failed {path}")
            elif ocean:
                heights = {name: float(re.search(r"\([^,]+, ([^,]+),", line)[1]) for name, line in events.items()}
                counts = {name: int(re.search(r"chunks=(\d+)", value)[1]) for name, value in events.items()}
                require([heights[key] for key in ("ocean", "surface", "submerged", "raised")] == [68, 62, 55, 98]
                        and counts["distant"] < min(counts["raised"], counts["restored"]),
                        f"Incomplete ocean route {path}")
            elif flying:
                positions = {name: tuple(map(float, re.search(r"\(([^)]+)\)", line)[1].split(",")))
                             for name, line in events.items()}
                require(positions["flight"][2] > positions["origin"][2] + 32 and
                        positions["west"][0] < positions["turn"][0] - 32 and
                        positions["back"] == positions["origin"], f"Unconfirmed movement {path}")
            elif streaming:
                counts = {name: int(re.search(r"chunks=(\d+)", value)[1]) for name, value in events.items()}
                require(counts["expanded"] > counts["initial"] > counts["shrunk"] and
                        counts["regrown"] > counts["settled"] > counts["shrunk"] and
                        "1200.5" in events["east3"] and "806.5" in events["south"] and
                        "16.5, 170.0, 6.5" in events["returned"], f"Incomplete stream {path}")
            else:
                require("minecraft:the_nether]" in events["nether"] and "minecraft:the_end]" in events["end"]
                        and "minecraft:overworld]" in events["overworld"] and float(events["rain"].split("rain=")[1]) > 0,
                        f"Incomplete world change {path}")
            shots = [f"screenshots/tour-{name}.png" for name in events]
            if not any((switching, streaming, flying, ocean)):
                dims = {name: struct.unpack(">II", (path / f"screenshots/tour-{name}.png").read_bytes()[16:24])
                        for name in ("ridge", "wide", "full", "window")}
                require(len(set(dims.values())) >= 3, f"No resize {dims}")
        else:
            require("ROUTE finished" in log and
                    re.findall(r"ROUTE (\w+) .*?distance=(\d+) chunks=(\d+)", log) ==
                    [("ridge", "8", "329"), ("short", "2", "49"), ("restored", "8", "329")],
                    f"Incomplete RTX route {path}")
            shots = [f"screenshots/check-{name}.png" for name in ("ridge", "short", "restored")]
        if "Voxy pure-Vulkan render core created" in log:
            renderer = "native-vulkan"
        elif "MDICSectionRenderer" in log:
            renderer = "desktop-gl"
        elif "OpenGL 4.1 with CPU terrain meshing" in log:
            renderer = "windows-gl41"
        else:
            raise SystemExit(f"Unproven accelerated backend in {path}")
        iris, packs = "absent", []
        if any(name.startswith("mods/iris-") for name in blobs):
            packs = [f for f in blobs if f.startswith("shaderpacks/")]
            if packs:
                require(switching or len(packs) == 1, "Unexpected pack inputs")
                marker = {"desktop-gl": "using pipeline 'IrisVoxyRenderPipeline'",
                          "windows-gl41": "Voxy OpenGL 4.1 uses Iris pack lighting",
                          "native-vulkan": "Voxy Vulkan terrain is using the Iris pack lighting shader"}[renderer]
                require(marker in log and all(sha((path / pack).read_bytes()) == blobs[pack] and
                        "Using shaderpack: " + Path(pack).name in log for pack in packs),
                        f"Unconfirmed pack activation in {path}")
                iris = "active"
            else:
                require("Shaders are disabled" in log or "Shaders have been disabled" in log, "Unconfirmed Iris state")
                iris = "off"
        require(path.name not in evidence["routes"], "Repeated route")
        evidence["routes"][path.name] = {"renderer": renderer, "iris": iris,
            "preset": "-Dvoxy.upstreamRendering=true" in inputs["args"],
            "pack": {pack: blobs[pack] for pack in sorted(packs)},
            "files": {f: sha((path / f).read_bytes()) for f in ("console.log", "inputs.json", *shots)}}
        if "-Dvoxy.verifyBuiltSectionOffsets=true" in inputs["args"]:
            flags = ['verifyBuiltSectionOffsets','verifyMeshing','verifyNodeManager','verifyWorldSectionExecution',
                     'trackBuffers','ensureTrackedObjectsAreFreed','trackObjectAllocationStacks']
            flags += ['debugDrawCounts'] if renderer=='native-vulkan' else ['checkSSBOMaxSize','glDebug']
            require(all(f'-Dvoxy.{flag}=true' in inputs["args"] for flag in flags),f"Incomplete guard set in {path}")
            counts = re.findall(r"Voxy draw counts: opaque=(\d+) translucent=(\d+) temporal=(\d+) sections=(\d+)",log)
            evidence["routes"][path.name].update(guards=flags,draw_readbacks=len(counts),
                peak_readbacks=[max(map(int,c)) for c in zip(*counts)],
                unfreed_markers=log.count("was not freed"))
            guarded[renderer,iris].append(path.name)
        if "-Dvoxy.geometryBufferSizeOverrideMB=1024" in inputs["args"]:
            capacities = [int(n) for n in re.findall(r"created with (\d+) geometry capacity", log)]
            require(capacities, f"Missing geometry allocation in {path}")
            evidence["routes"][path.name]["geometry_bytes"] = capacities
            overrides[renderer, iris].append(path.name)
        if digest == ao_build or revision == water_revision:
            result = (path / "exit.json").read_bytes()
            require(json.loads(result)["exitCode"] == 0, f"Nonzero exit in {path}")
            evidence["routes"][path.name]["files"]["exit.json"] = sha(result)
        if renderer == "native-vulkan":
            passes = collections.Counter(re.findall(r"Voxy path: (opaque|temporal|translucent)\b", log))
            if len(passes) == 3:
                evidence["routes"][path.name]["draw_markers"] = dict(passes)
                draws[renderer, iris].append(path.name)
        if 'Inserted device layer "VK_LAYER_KHRONOS_validation"' in log:
            errors = len(re.findall("Validation Error|VUID-|SYNC-HAZARD", log))
            evidence["routes"][path.name]["validation_messages"] = errors
            validated[renderer, iris].append(path.name)
        elif path.name.startswith(("final-validation","water-validation")):
            raise SystemExit(f"Missing device validation layer in {path}")
        if switching:
            require(iris == "active", "Missing pack inputs")
            evidence["routes"][path.name].update(packs=observed, events=events)
            switches[renderer, iris].append(path.name)
        elif ocean:
            evidence["routes"][path.name].update(heights=heights, events=events)
            oceans[renderer, iris].append(path.name)
        elif flying:
            evidence["routes"][path.name].update(positions=positions, events=events)
            flights[renderer, iris].append(path.name)
        elif streaming:
            evidence["routes"][path.name].update(chunks=counts, events=events)
            streams[renderer, iris].append(path.name)
        elif tour:
            evidence["routes"][path.name].update(dimensions=dims, events=events, restored=dims["ridge"] == dims["window"])
            tours[renderer, iris].append(path.name)
        else:
            routes[renderer, iris].append(path.name)
        for mod, mod_hash in blobs.items():
            if mod.startswith("mods/nvidium-"):
                active = "Enabling Nvidium" in log and "Disabling Nvidium" not in log
                evidence["routes"][path.name].update(nvidium=active, nvidium_sha256=mod_hash)
                if mod_hash == "fe05a484c9a2b4195969f3756f62f4728d8999985930bc261a287e59001cb863":
                    samples = re.findall(r"Vulkan solid mesh frame (\d+): (\d+) sections, (\d+) quads", log)
                    enabled = "-Dnvidium.vulkanMesh=true" in log
                    require(renderer == "native-vulkan" and
                            (enabled or "-Dnvidium.vulkanMesh=false" in log) and
                            enabled == bool(samples) and (not enabled or any(int(s[2]) > 0 for s in samples)),
                            f"Nvidium Vulkan state mismatch in {path}")
                    evidence["routes"][path.name].update(mesh_samples=samples, mesh_enabled=enabled)
                if active:
                    nvidium[renderer, iris].append(path.name)

    for path in args.commands:
        data = json.loads((path / "results.json").read_bytes())
        log = (path / "menu.log").read_bytes()
        require(data["jar_sha256"] == digest and sha(log) == data["log_sha256"] and
                b"Using graphics device: NVIDIA GeForce RTX 5090" in log and
                len(data["dispatch"]) == 18 and data["shutdowns"] == 3 and data["reopened_occupied"] > 0 and
                len(data["completed_chunks"]) == 7 and min(data["completed_chunks"]) > 0 and
                len(data["cancelled_chunks"]) == 2, "Incomplete command fixture")
        renderer = {"vulkan": "native-vulkan", "opengl": "desktop-gl"}[data["backend"]]
        require(path.parent.name not in evidence.setdefault("commands", {}), "Duplicate command fixture")
        evidence["commands"][path.parent.name] = data
        commands[renderer, "absent"].append(path.parent.name)

    if args.storage:
        data = json.loads((args.storage / "results.json").read_bytes())
        require(set(data["jars"].values()) == {digest, ref_hash} and
                data["log_sha256"] == sha((args.storage / "storage.log").read_bytes()) and
                data["images"]["original"] == data["images"]["migration"] == data["images"]["reopen"],
                "Storage result mismatch")
        evidence["storage"] = data
        for name in ("da20", "da23", "da24"):
            scoped[name] = ("storage", "Generated 26.3 section data matched twice after reopen on RocksDB and LMDB. No deployed store tested.")
        if data.get("regions"):
            require("PASS 26.3 Anvil import and RocksDB reopen" in
                    (args.storage / "storage.log").read_text(errors="replace"), "Missing Anvil result")
            for name in ("da49", "da51", "da52", "da53", "da54"):
                scoped[name] = ("storage", "26.3 Anvil import and RocksDB reopen passed for copied vanilla regions.")

    if args.menu:
        evidence["menu"] = {}
        for mode, expected in (("opening", "true"), ("factory", "false")):
            profile = args.menu / mode
            data = (profile / "menu.log").read_bytes()
            require(sha((profile / "mods/voxy.jar").read_bytes()) == digest and
                    f"PASS 11 Sodium reset bindings upstream={expected} distinct=9" in data.decode(errors="replace"),
                    f"Unconfirmed menu binding {mode}")
            evidence["menu"][mode] = sha(data)
        scoped["co03"] = ("menu", "11 live Sodium reset bindings passed for both profiles. Nine reset values differed.")

    if args.sessions:
        data = (args.sessions / "sessions.log").read_bytes()
        log = data.decode(errors="replace")
        require(sha((args.sessions / "game/mods/voxy.jar").read_bytes()) == digest and
                "PASS including world resets with 40 logins, 7 respawns, 17 writes and 94208 reopened voxels" in log and
                "PASS manual worldId rotation and opt-in report resets" in log and log.count("Instance shutdown") == 33,
                "Unconfirmed multiplayer session results")
        evidence["sessions"] = sha(data)
        for name in ("in05", "in07", "in09", "in12", "in14", "in15", "in16", "in18"):
            scoped[name] = ("sessions", "Loopback session fixture passed, including manual and reported resets."
                            " Silent replacement without a changed ID remains undetectable.")

    if args.redis:
        require((args.redis / "jar.sha256").read_text().strip() == digest, "Another Redis test package")
        evidence["redis"] = {}
        for auth in (False, True):
            client = (args.redis / f"test-{auth}.log").read_bytes()
            server = (args.redis / f"redis-{auth}.log").read_bytes()
            require(f"PASS Redis auth={str(auth).lower()}, 768 sections, 1536 reads" in client.decode(errors="replace")
                    and b"ready to exit" in server, "Incomplete Redis run")
            evidence["redis"][str(auth)] = {"client": sha(client), "server": sha(server)}
        scoped["da25"] = ("redis", "768 sections and 1,536 reads each with authentication on and off."
                           " Loopback only. Test a deployed Redis service.")

    if args.render:
        data = json.loads((args.render / "results.json").read_bytes())
        require(data["packages"]["voxy"]["sha256"] == digest, "Renderer result used a different JAR")
        for file, log in data["logs"].items():
            require(Path(file).name == file and sha((args.render / file).read_bytes()) == log["sha256"], file)
        evidence["render"] = {"manifest": sha((args.render / "results.json").read_bytes()),
                              "logs": {k: v["sha256"] for k, v in data["logs"].items()}}
        if data["matched"]:
            require(data["packages"]["reference"]["sha256"] == ref_hash, "Another reference was used")
            for pair, expected in data["matched"].items():
                for item in pair.split(" = "):
                    require(Path(item).name == item and sha((args.render / item).read_bytes()) == expected, item)
            evidence["render"]["matched"] = data["matched"]
            for suffix in ("common", "model", "selection"):
                require(f"reference-winner.{suffix} = candidate.{suffix}" in data["matched"], suffix)
            require("reference-winner.raw = preset-winner.raw" in data["matched"], "No lighting comparison")
            for name in ("da04", "da06", "da10", "da12", "da13", "mo17"):
                scoped[name] = ("render", "ModelParity paired default field, selection and model fixtures matched. Modded inputs remain open.")
            stats = (args.render / "candidate.log").read_text(errors="replace")
            light = re.search(r"Single-step differences vs upstream: (\d+) block/biome, (\d+) light", stats)
            require(light and light[1] == "0", "Missing or differing reference selection")
            scoped["da11"] = ("render", f"Default changed {light[2]} light values. Preset matched 26.3 reductions.")
            if "PASS migration and reopen of 35723 vanilla states" in stats:
                scoped["da05"] = ("render", "Migrated and reopened 35,723 vanilla states including both old jukebox states.")
        if "vulkan-subgroup.log" in data["logs"]:
            for mode in ("default", "subgroup"):
                log = (args.render / f"vulkan-{mode}.log").read_text(encoding="utf8", errors="replace")
                require("adopted Minecraft device: NVIDIA GeForce RTX 5090" in log and
                        "PASS 4 contexts, 512 queue dispatches" in log and "4 draw batches, 0 live buffers" in log and
                        not re.search(r"VUID-|Validation Error|SYNC-HAZARD", log), "Incomplete GPU regression")
            for name in "re23 re24 re31 re33 re34 re36".split():
                vk[name] = "Standalone Vulkan regression exercised traversal, depth, draw generation, sorting and capture. No game or pack comparison."

    for path in args.failed_route:
        log = (path / "console.log").read_bytes()
        jar, = (path / "mods").glob("voxy-*.jar")
        require(sha(jar.read_bytes()) == digest and b"OpenGL 4.1 with CPU terrain meshing" in log and
                b"FATAL ERROR in native method" in log and b"GL40C.glBlendFuncSeparatei" in log, "Unknown GL failure")
        evidence.setdefault("failed", {})[path.name] = {"log_sha256": sha(log), "renderer": "windows-gl41",
            "error": "Fatal glBlendFuncSeparatei call in the forced CPU renderer on Windows"}
    if digest == ao_build and "final-vkpolicy" in routes["native-vulkan", "absent"]:
        after = next(path for path in args.route if path.name == "final-vkpolicy")
        before = after.parent / "w-vkpolicy"
        reference = after.parent / "ref2"
        water = after.parent / "probe-waterpixels"
        ao = {}
        for path, expected in ((after, digest), (water, digest), (reference, ref_hash),
                               (before, "86f1c8f313a5af3e08fbc654d930d7546e8dfe51e16752ad0fe8a21d7f918de2")):
            jars = list((path / "mods").glob("voxy-*.jar"))
            require(len(jars) == 1 and sha(jars[0].read_bytes()) == expected, f"Wrong AO package {path}")
            ao[path.name] = {"sha256": expected, "inputs": sha((path / "inputs.json").read_bytes()),
                             "images": {phase: sha((path / f"screenshots/check-{phase}.png").read_bytes())
                                        for phase in ("ridge", "short", "restored")}}
        output = subprocess.check_output([sys.executable, "-B", repo / "tools/windows/check_upstream_ao.py",
                                          reference, before, after, "--water", water], text=True)
        require(re.findall(r"remaining pixels also changed by tint (\d+)", output) == ["77", "80", "77"],
                "Archived water diagnostic changed")
        require(re.findall(r"(\w+) pixels over 32 (\d+) -> (\d+)", output) ==
                [("ridge", "91", "83"), ("short", "2161", "161"), ("restored", "91", "83")],
                "Archived AO pixels changed")
        evidence["ao"] = {**ao, "metrics": output.splitlines()}
    if revision == water_revision and "water-vkpolicy" in routes["native-vulkan", "absent"]:
        after = next(path for path in args.route if path.name == "water-vkpolicy")
        reference, before = after.parent / "ref2", after.parent / "final-vkpolicy"
        for path, expected in ((before, ao_build), (reference, ref_hash)):
            jar, = (path / "mods").glob("voxy-*.jar")
            require(sha(jar.read_bytes()) == expected, f"Wrong paired artifact {path}")
        output = subprocess.check_output([sys.executable, "-B", repo / "tools/windows/check_upstream_ao.py",
                                          reference, before, after], text=True)
        require(re.findall(r"(\w+) pixels over 32 (\d+) -> (\d+)", output) ==
                [("ridge", "83", "3"), ("short", "161", "75"), ("restored", "83", "3")],
                "Archived water preset pixels changed")
        evidence["fluid_faces"] = dict(metrics=output.splitlines(), previous=ao_build,
                                        reference=ref_hash, route=after.name)
    files["evidence.json"] = json.dumps(evidence, sort_keys=True, indent=2) + "\n"
    linked = files["abi.tsv"].count("\n") > 1
    exceptions = {"co31": "No registered upstream shortcuts. Debug modes are separate.",
                  "in11": "No upstream network terrain protocol.", "da29": "LZMA2 storage is an upstream stub.",
                  "da33": "Conditional storage has no working upstream router.",
                  "da40": "No upstream remote pregeneration service."}
    only = {"in31": "apple-gl41", "in41": "desktop-gl", "in42": "apple-gl41", "x21": "apple-gl41",
            "x23": "apple-gl41", "x25": "apple-gl41", "in39": "desktop-gl", "x08": "apple-gl41"}
    policies = {
        "co02": "Malformed files are backed up before resetting by default. Check ACLs and automatic menu saves.",
        "co03": "Opening values are the default reset targets. Check hot apply and conflict handling.",
        "in15": "26.4 lacks the old login seed. Test a changing report key or explicitly rotate the world ID.",
        "da11": "Compare default and upstreamRendering=true with independent fresh caches.",
        "in39": "Inspect the 26.4 Nvidium callback and compare depth outputs. A Vulkan implementation is separate.",
    }
    if digest == ao_build or revision == water_revision:
        policies["re40"] = ("The Vulkan upstream ambient occlusion preset now leaves corner shading to SSAO. "
                            "Compare against matching vanilla, cutout and water captures.")
    rows = []
    feature_rows = []
    status_counts = collections.defaultdict(collections.Counter)
    for old_case in cases:
        name, renderer, iris = (old_case[k] for k in ("ID", "Renderer", "Iris"))
        a = features[name]
        state, test, result = pending, "", "No targeted result for this artifact and case."
        runs = routes[renderer, iris]
        if name in ("bu01", "bu02", "bu03", "bu04", "bu06", "bu07", "bu09", "bu12", "in01", "in03",
                    "in10", "re01", "re03", "ir01"):
            runs = runs + switches[renderer, iris] + streams[renderer, iris] + tours[renderer, iris] + flights[renderer, iris] + oceans[renderer, iris]
        tour_runs = tours[renderer, iris]
        follow = policies.get(name, old_case["Remaining check"])
        if name in exceptions:
            state, follow = na, exceptions[name]
        elif name in only and only[name] != renderer:
            state, follow = na, "Feature is specific to " + only[name] + "."
        elif name in ("in43", "x14") and renderer not in ("native-vulkan", "moltenvk"):
            state, follow = na, "Vulkan submission or attachment ownership only."
        elif name == "bu18":
            state, follow = blocked, "Requires hosted GitHub Actions execution."
        elif name == "in20":
            state, follow = blocked, "Requires an authenticated Realms account and a live minigame."
        elif name == "in38":
            state, follow = blocked, "Requires compatible Vivecraft and tracked VR hardware."
        elif name in ("co18", "co19", "co20", "co21", "co23", "co24", "co25", "co26", "co27", "co28") and commands[renderer, iris]:
            state, test = partial, " ".join(commands[renderer, iris])
            result = "Live dispatch and shutdown passed. Seven imports completed, two cancelled and persisted occupancy reopened."
        elif name in ("co39","co40") and guarded[renderer,iris]:
            trials=guarded[renderer,iris]
            markers=sum(evidence["routes"][key]["unfreed_markers"] for key in trials)
            state, test = (failed if markers and name=="co40" else partial), " ".join(trials)
            result=f"Guarded 8/2/8 session and shutdown completed. {markers} unfreed-object log markers."
            follow="Verify rejection paths separately. Passing a flag and completing a route cannot show all guards executed."
        elif name == "co51" and guarded[renderer,iris] and renderer=="native-vulkan":
            test=guarded[renderer,iris][0]
            count=evidence["routes"][test]["draw_readbacks"]
            state=partial if count else failed
            result=f"Captured {count} indirect draw counter readbacks. No per-pixel depth verdict."
        elif name == "co37" and overrides[renderer, iris]:
            trials = overrides[renderer, iris]
            actual = [n for key in trials for n in evidence["routes"][key]["geometry_bytes"]]
            state, test = (partial if set(actual) == {1024**3} else failed), " ".join(trials)
            result = f"Requested 1024 MiB. Observed {sorted(set(actual))} bytes over {len(actual)} renderer starts."
            follow = "Compare fallback, sparse buffer defaults and upper bounds independently."
        elif name == "re30" and draws[renderer, iris]:
            state, test = partial, " ".join(draws[renderer, iris])
            result = ("Live Vulkan opaque, temporal and translucent draw markers observed. "
                      "Per-pass pixel ownership and order remain unverified.")
        elif name == "x14" and validated[renderer, iris]:
            errors = sum(evidence["routes"][run]["validation_messages"] for run in validated[renderer, iris])
            state, test = failed if errors else partial, " ".join(validated[renderer, iris])
            result = (f"KHRONOS validation device layer inserted. {errors} validation error, VUID or synchronization "
                      "hazard markers in logs. Attachment contents still need targeted comparison.")
        elif name in ("mo24", "mo29", "mo34", "mo35", "re25") and oceans[renderer, iris]:
            state, test = partial, " ".join(oceans[renderer, iris])
            result = "Ocean test captured camera heights 68, 62, 55 and 98, then shortened and restored distance."
            if renderer == "native-vulkan" and iris == "absent" and "fluid_faces" in evidence:
                test += " fluid_faces"
                result += " The paired 8/2/8 preset changed from 83/161/83 to 3/75/3 pixels over 32. Residual edge differences remain."
            if renderer == "native-vulkan" and iris == "absent" and "ao" in evidence:
                test += " ao"
                result += " Separate diagnostic touched 77/80/77 residual pixels. No attribution to one fluid feature."
        elif name in ("mo29", "mo34") and renderer == "native-vulkan" and iris == "absent" and "ao" in evidence:
            state, test = partial, "ao"
            result = ("Debug water tint changed 77/80/77 of the 83/161/83 remaining pixels over threshold. "
                      "Shared coverage does not establish the cause or isolate a specific fluid feature.")
        elif name == "re40" and renderer == "native-vulkan" and iris == "absent" and "ao" in evidence:
            state, test = partial, "ao"
            result = ("Vulkan preset against 26.3 at 8/2/8 chunks. Pixels with any channel error over 32 "
                      "fell from 91/2161/91 on 07bafcd to 83/161/83 on e759e72. Residual differences remain.")
        elif name in ("re06", "re12") and flights[renderer, iris]:
            state, test = partial, " ".join(flights[renderer, iris] + streams[renderer, iris])
            result = "Two forward flight legs with a turn and return to origin. No per-frame coverage comparison."
            if streams[renderer, iris]:
                result += "Additional long travel at distances 8/32/2/32/8."
        elif name in ("re06", "re12", "re16", "re28") and streams[renderer, iris]:
            state, test = partial, " ".join(streams[renderer, iris])
            result = "Captured long travel and load changes at distances 8/32/2/32/8. No per-frame coverage comparison."
        elif name in ("ir06", "x15") and switches[renderer, iris]:
            state, test = partial, " ".join(switches[renderer, iris])
            result = "Live activation, switching, reload and deactivation passed. No reference image verdict."
            follow = "Compare shader timing and attachment output with a compatible reference."
        elif name in ("bu01", "bu02", "bu03", "bu04", "bu06", "bu07", "bu09", "bu12", "in01", "in03",
                       "in10", "re01", "re03", "re12", "ir01") and runs:
            state, test = partial, " ".join(runs)
            result = "26.4 client with Loader 0.20.1, API 0.169.3 and Sodium 0.9.4 completed RTX 5090 route and shutdown."
            if name == "bu01":
                state, follow = equivalent, "Target version only. Render output and performance are separate checks."
            if name in ("bu04", "ir01"):
                result += " Iris state confirmed at runtime: " + iris + "."
                follow = "Verify other supported versions. Active packs lack a matched upstream renderer."
        elif name in ("in07", "re06", "re09", "re44", "re46", "mo10", "mo15", "mo28", "mo34") and tour_runs:
            state, test = partial, " ".join(tour_runs)
            result = "RTX tour captured window changes, rain, water, glass, leaves, travel, three dimensions and reload. No visual parity verdict."
            for route in tour_runs:
                item = evidence["routes"][route]
                if not item["restored"]:
                    result += f" {route} did not restore the initial window dimensions."
        elif name == "in39" and nvidium[renderer, iris]:
            state, test = partial, " ".join(nvidium[renderer, iris])
            result = "Nvidium enabled on NVIDIA GL for 8/2/8. Individual hook output requires comparison."
        elif name in scoped:
            test, result = scoped[name]
            state = failed if name == "in47" and linked else partial
            if name in ("da04", "da06", "da10", "da12") and test == "render":
                state = equivalent
                result = {"da04": "16 cubed input, four reductions and 32 cubed section resolution checked.",
                          "da06": "1,048,576 field compositions and decodes matched 26.3.",
                          "da10": "Default block and biome selection matched all 196,608 paired reductions.",
                          "da12": "All 14,641 sky and block light sum pairs for air matched 26.3."}[name]
            if name == "da20" and test == "storage":
                state = equivalent
                follow = "Applies to the 26.3 storage format. Tall-world keys use additional bits."
            if name == "co02":
                state = improved
                result = "Default settings recovered and six malformed files retained byte-exact backups. 26.3 overwrites the originals."
        elif name in ("co02", "co03", "in15", "da11"):
            state, result = partial, "Compatibility mechanism present. " + policies[name]
        elif renderer in ("apple-gl41", "moltenvk") and name.startswith(("ir", "mo", "re", "x")) and name not in (
                "x04", "x05", "x06", "x10", "x11", "x13"):
            state, follow = blocked, "Requires native Apple graphics hardware. " + follow
        elif name.startswith("ir") and iris == "active":
            state, follow = blocked, "No shared compatible upstream pack runtime. " + follow
            if routes[renderer, iris] or switches[renderer, iris]:
                test = " ".join(routes[renderer, iris] + switches[renderer, iris])
                result = "Active Iris route observed. No upstream pack verdict."
        elif name in vk and renderer == "native-vulkan" and iris == "absent":
            state, test, result = partial, "render", vk[name]
        rows.append([name, a["feature"], renderer, iris, state, test, result, follow])
        status_counts[name][state] += 1
    for name, a in features.items():
        paths = sorted(set(a.get("upstreamSource", []) + a["currentSource"] + a["forkSource"] + changes[name]))
        related = [delta[Path(path).name] for path in changes[name]]
        observations = list(dict.fromkeys(r[6] for r in rows if r[0] == name and r[5]))
        observations = observations or [exceptions.get(name, "No targeted behavioral evidence in this run.")]
        feature_rows.append([name, a["feature"], a["upstream"], " ".join(d[1] for d in related) or "See 26.3 scope",
                             a["current"], " ".join([d[2] for d in related] + [policies.get(name, "")]).strip(),
                             " ".join(observations),
                             sum(p in port and port[p] == new.get(p) for p in paths),
                             sum(p in port and port[p] != new.get(p) for p in paths),
                             " | ".join(f"{k} ({v})" for k, v in sorted(status_counts[name].items())),
                             " ".join(p for p in paths if p in port),
                             " ".join(p for p in paths if p not in port)])
    files["features.csv"] = table(["ID", "Feature", "26.3 audit", "26.4 dev changes", "Historical port review",
                                   "Changes and policy", "Current observations by case", "Same dev files", "Changed or new files",
                                   "Case classification", "Port paths", "Missing or renamed"], feature_rows)
    headers = ["ID", "Feature", "Renderer", "Iris", "Status", "Evidence key", "Observed", "Next or reason"]
    if digest == ao_build:
        archived = git("show", previous + ":docs/parity/windows/cases.csv")
        prior = {(r["ID"], r["Renderer"], r["Iris"]): r
                 for r in csv.DictReader(io.StringIO(archived.decode()))}
        require(prior.keys() == set(keys), "Historical grid no longer matches")
        headers += ["a2ae4130 status", "a2ae4130 evidence key", "a2ae4130 observed"]
        for row in rows:
            old_case = prior[row[0], row[2], row[3]]
            row.extend([old_case["Status"], old_case["Evidence key"],
                        old_case["Observed"] if old_case["Evidence key"] else ""])
    files["cases.csv"] = table(headers, rows)
    totals = collections.Counter(row[4] for row in rows)
    summary = f"""# Windows parity audit

The [333 features](features.csv) map to [3,996 renderer and Iris cases](cases.csv).
The [27 changed upstream files](upstream.csv) cover six commits since the 26.3 reference.
The earlier audit stays in [register.json](../register.json). Historical notes have no verification weight here.
Each row uses the artifact below. Join the tables by ID for the narrower renderer and Iris applicability,
evidence identifier, result and remaining work. An empty evidence key indicates no targeted test.

| Input | Revision | SHA-256 |
| --- | --- | --- |
| Original 26.3 | `{base}` | `{ref_hash}` |
| Upstream 26.4 dev | `{dev}` | Source only |
| Candidate | `{revision}` | `{digest}` |

The upstream 26.4 build fails at `VoxyRenderSystem.java` lines 361 and 367.
RenderPearl lacks `_glUseProgram` and `_glBindVertexArray` on GlStateManager.
The arithmetic check compiles just the original position helpers from both revisions and calls the packaged port.
The [ABI comparison](abi.tsv) checks public and protected descriptors against the built 26.3 JAR.

- {key_result}
- {abi}
- All {len(suites)} registered regression programs completed against this exact JAR. The harness compiles tests from the embedded revision. It excludes Gradle's mod class directories.
- [Evidence keys and hashes](evidence.json) identify shared fixtures. A repeated key is one test, including when a CPU result appears under all twelve configurations.
- [Source inventory](surface.csv) compares literal properties, configuration defaults, command names, mixins, access rules, translations and dependency declarations. Locations and declarations alone establish no behavior.

| Classification | Rows |
| --- | ---: |
"""
    for status in (equivalent, improved, pending, partial, failed, blocked, na):
        summary += f"| {status} | {totals[status]} |\n"
    for status in (equivalent, improved, failed):
        ids = sorted({row[0] for row in rows if row[4] == status})
        if ids:
            noun = "feature ID" if len(ids) == 1 else "distinct feature IDs"
            summary += f"\n**{status}** applies to {len(ids)} {noun} ({', '.join(ids)}) within the tested scope.\n"
    summary += """
### Native route coverage

Cells list completed RTX 5090 game routes from this artifact. A dash means no accepted run.
The Apple rows track physical Apple renderers only. The GL 4.1 path on Windows is a separate check.

| Renderer | Iris absent | Iris off | Pack active |
| --- | --- | --- | --- |
"""
    for renderer in (*devices, "windows-gl41"):
        cells = []
        for state in states:
            names = []
            for name in (routes[renderer, state] + tours[renderer, state] + switches[renderer, state]
                         + streams[renderer, state] + flights[renderer, state] + oceans[renderer, state]):
                item = evidence["routes"][name]
                detail = "preset" if item["preset"] else "default"
                if item.get("dimensions"):
                    detail += ", tour"
                    if not item["restored"]:
                        detail += ", window size not restored"
                if item.get("chunks"):
                    detail += ", distance 32 travel"
                if item.get("positions"):
                    detail += ", flight"
                if item.get("heights"):
                    detail += ", ocean"
                if "validation_messages" in item:
                    detail += f", {item['validation_messages']} validation error markers"
                if "mesh_enabled" in item:
                    detail += ", local Nvidium Vulkan solid mesh " + ("enabled" if item["mesh_enabled"] else "control")
                elif "nvidium" in item:
                    build = {"155066ac586ddbb89251226cc33c7e0f6eeab074a3ebf7463a0382ab3f488784": "local",
                             "d009d7696a6e10a7c5e308920f7fa56bd1e38e1072318e04b1ca00a17c3685b2": "official"
                             }.get(item["nvidium_sha256"], item["nvidium_sha256"][:8])
                    detail += f", Nvidium {build}" + (" enabled" if item["nvidium"] else " installed without confirmed activation")
                if item.get("packs"):
                    detail += ", live pack switches"
                elif item["pack"]:
                    detail += ", " + Path(next(iter(item["pack"]))).name
                names.append(f"`{name}` ({detail})")
            cells.append(", ".join(names) or "-")
        summary += "| " + " | ".join([renderer, *cells]) + " |\n"
    for name, issue in evidence.get("failed", {}).items():
        summary += f"\n**Failed verification** in `{name}`. {issue['error']}. This supplements the grid and does not describe Apple hardware.\n"
    summary += """
Verified results apply only to the operation in the observed column. Shared CPU results repeat across
renderer and Iris combinations for filtering. For example, the twelve section encoding rows represent one
paired migration experiment. A confirmed target version covers running Minecraft 26.4 with the pinned dependencies.
Partial covers measured subsets and documented compatibility modes. Pending rows require a fresh behavioral test.
A blocked comparison can still admit local smoke checks. Apple GL and MoltenVK require an Apple machine.
Iris active needs a compatible upstream reference for equivalence. Both upstream versions reject Iris 1.12 or newer.
Inactive integration checks remain separate. No renderer is certified by a launch or an isolated shader test.

Reproduce with Python 3.11+, JDK 25 in JAVA_HOME and the sibling classpath files generated by
`tools/windows/classpath.gradle`. Supply the JARs above and keep the raw evidence directories.
Run the regression command in a fresh output directory. The matrix command below checks the archived
results, including log hashes. Rerunning tests changes timestamps in those logs. Use `--write` for a new checkpoint.

```powershell
./gradlew.bat -I tools/windows/audit.gradle writeAuditClasspath
python -B tools/windows/regressions.py $candidate ../new-regression-run
python tools/windows/matrix.py --reference $reference --jar $candidate"""
    for kind in ("regressions", "render", "storage", "menu", "sessions", "redis"):
        if getattr(args, kind):
            rel = os.path.relpath(getattr(args, kind), repo).replace(chr(92), "/")
            summary += f' --{kind} "{rel}"'
    for path in args.route:
        summary += f' --route "../runs/{path.name}"'
    for path in args.failed_route:
        summary += f' --failed-route "../runs/{path.name}"'
    for path in args.commands:
        rel = os.path.relpath(path, repo).replace(chr(92), "/")
        summary += f' --commands "{rel}"'
    summary += "\n```\n"
    if digest == ao_build:
        link = f"https://github.com/derekschinke/voxy/blob/{previous}/docs/parity/windows"
        if {"nvm-paired-on", "nvm-paired-control"} <= set(evidence["routes"]):
            summary += """
The Nvidium Vulkan runs use the separate local vk1 build. The opt-in route logged solid mesh
draws and the control logged none. This establishes coexistence on this route. The upstream
GL viewport hook in case in39 remains specific to desktop GL.
"""
        if "ao" in evidence:
            summary += """
### Vulkan ambient occlusion

The upstream preset's 8/2/8 route produced **83/161/83** pixels with a maximum channel difference
above 32 against the 26.3 OpenGL captures. The earlier 07bafcd build produced 91/2,161/91.
Each frame is 854 by 480. The check verifies the save and camera driver, then compares the entire
frame. This measures a preset improvement on one route. A separate diagnostic that tints
water magenta affected 77/80/77 of the remaining pixels. The overlap warrants investigation.
The matrix reruns this comparison using NumPy and Pillow.

```powershell
python -B tools/windows/check_upstream_ao.py ../runs/ref2 ../runs/w-vkpolicy ../runs/final-vkpolicy --water ../runs/probe-waterpixels
```
"""
        summary += f"""
### Earlier tests

The final three columns of cases.csv preserve the [a2ae4130 results]({link}/summary.md)
and [evidence identifiers]({link}/evidence.json) for comparison. This includes the distance 32
streaming test, two flight routes and live imports. The production change since that build is
in RenderDataFactory. The Vulkan upstream ambient occlusion preset skips baked corner shading.
Only current observations contribute to the counts above.

The [07bafcd report](https://github.com/derekschinke/voxy/blob/31b54ee16a307d7aab71d95cce13be855ec918e3/docs/parity/windows/summary.md)
preserves earlier pack, resize and dimension runs and the Windows CPU renderer crash.

Run `python -B tools/windows/refresh.py --write` to incorporate completed `final-*`, `warm-*`,
`nvm-paired-*` and `bench-*` routes from this workspace. Omit `--write` to verify. Reference copies are
excluded and missing shutdown or completion markers are reported.
"""
    elif digest.startswith("4075a6d25dff17e8"):
        summary += """
The [07bafcd report](https://github.com/derekschinke/voxy/blob/31b54ee16a307d7aab71d95cce13be855ec918e3/docs/parity/windows/summary.md)
records earlier pack, resize, travel and dimension runs and the Windows CPU renderer crash.
No earlier run counts toward this table.

Run `python -B tools/windows/refresh.py --write` to include newly completed `n-*`, `warm-*`
and `bench-*` candidate routes from the same workspace. Omit `--write` to check the report.
The script lists runs missing a completion or shutdown marker and skips benchmark reference copies.
"""
    if revision == water_revision:
        summary += """
### Water preset follow-up

The [integrated water comparison](../windows-water.md) measures the full-resolution
Vulkan fluid adjustment against the earlier [RTX checkpoint](../windows/summary.md).
Only trials using this exact candidate contribute to the current classifications.
The earlier build has additional timing, resize, command and integration evidence.
"""
    files["summary.md"] = summary
    if args.write:
        out.mkdir(exist_ok=True)
    for filename, content in files.items():
        target = out / filename
        if args.write:
            target.write_bytes(content.encode())
        else:
            require(target.read_text(encoding="utf8") == content, f"Stale {filename}")
    print(revision, digest, key_result, abi, dict(totals), sep="\n")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--reference", type=Path, required=True)
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--regressions", type=Path, required=True)
    parser.add_argument("--storage", type=Path)
    parser.add_argument("--menu", type=Path)
    parser.add_argument("--sessions", type=Path)
    parser.add_argument("--redis", type=Path)
    parser.add_argument("--render", type=Path)
    parser.add_argument("--route", type=Path, action="append", default=[])
    parser.add_argument("--failed-route", type=Path, action="append", default=[])
    parser.add_argument("--commands", type=Path, action="append", default=[])
    parser.add_argument("--write", action="store_true")
    run_audit(parser.parse_args())
