"""Check the 8/2/8 Vulkan AO regression against paired, unmodified upstream images."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import zipfile

import numpy as np
from PIL import Image


def inspect(run, candidate):
    args = json.loads((run / "inputs.json").read_text())
    if candidate and "-Dvoxy.upstreamRendering=true" not in args["args"]:
        raise ValueError("Missing comparison preset")
    log = (run / "console.log").read_text(errors="replace")
    backend = "vulkan" if candidate else "opengl"
    if ("using graphics backend " + backend not in log.lower()
            or "Using graphics device: NVIDIA GeForce RTX 5090" not in log
            or "ROUTE finished" not in log or (run / "crash-reports").exists()):
        raise ValueError("Incomplete native route " + run.name)
    views = re.findall(r"ROUTE (\w+) \(16.5, 170.0, 6.5\) 0.0 20.0 distance=(\d+) chunks=(\d+)", log)
    if views != [("ridge", "8", "329"), ("short", "2", "49"), ("restored", "8", "329")]:
        raise ValueError("Route changed " + run.name)
    world = {k: v for k, v in args["files"].items() if k.startswith("saves")}
    if not world:
        raise ValueError("No world manifest")
    if mods(run) != {k.split("\\")[-1]: v for k, v in args["files"].items()
                     if k.startswith("mods\\") and k.endswith(".jar")}:
        raise ValueError("Changed artifacts " + run.name)
    with zipfile.ZipFile(run / "mods/route.jar") as jar:
        return world, jar.read("parity/Route.class")


def mods(run):
    return {j.name: hashlib.sha256(j.read_bytes()).hexdigest() for j in (run / "mods").glob("*.jar")}


def image(run, phase):
    with Image.open(run / "screenshots" / ("check-" + phase + ".png")) as capture:
        if capture.size != (854, 480):
            raise ValueError("Resolution changed " + run.name)
        return np.asarray(capture.convert("RGB"), dtype=np.int16)


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("reference", type=Path)
    p.add_argument("before", type=Path)
    p.add_argument("after", type=Path)
    p.add_argument("--water", type=Path)
    a = p.parse_args()
    identity = inspect(a.reference, False)
    for run in (a.before, a.after):
        if inspect(run, True) != identity:
            raise ValueError("World or camera driver mismatch " + run.name)
    if a.water:
        # Route jars are rebuilt for each run. Compare their contents without ZIP timestamps.
        def inputs(run):
            jars = mods(run)
            jars.pop("route.jar")
            with zipfile.ZipFile(run / "mods/route.jar") as jar:
                return jars, {path: jar.read(path) for path in jar.namelist()}

        if inspect(a.water, True) != identity or inputs(a.water) != inputs(a.after):
            raise ValueError("Fluid diagnostic inputs changed")
        if "Voxy debug: water quads painted magenta" not in (a.water / "console.log").read_text(errors="replace"):
            raise ValueError("Missing fluid diagnostic")
    for phase in ("ridge", "short", "restored"):
        ref = image(a.reference, phase)
        errors = [np.abs(image(run, phase) - ref).max(axis=2) for run in (a.before, a.after)]
        before, after = (np.count_nonzero(d > 32) for d in errors)
        print(phase, "pixels over 32", before, "->", after,
              "mean max-channel error", *(round(float(d.mean()), 5) for d in errors))
        if a.water:
            tint = np.abs(image(a.water, phase) - image(a.after, phase)).max(axis=2)
            print("  remaining pixels also changed by tint", np.count_nonzero((tint > 32) & (errors[1] > 32)))
        if after > before or (phase == "short" and (after == before or errors[1].sum() >= errors[0].sum())):
            raise AssertionError("Vulkan upstream AO regression in " + phase)
