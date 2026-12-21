# Terrain diagnostics (co38)

Each setting is a JVM property read at startup. The default is false. Restart the test client to change a setting. Labeling leaves the host callbacks and message filters in place.

| Property | GL 4.1 CPU terrain | Vulkan and MoltenVK |
| --- | --- | --- |
| `-Dvoxy.glDebug=true` | Name terrain and Iris opaque and water programs through core or KHR debug, then EXT debug label where available. Otherwise log the program ID and name. | Name compute and graphics pipelines through the host's enabled VK_EXT_debug_utils extension. Otherwise log the pipeline handle and name. |
| `-Dvoxy.hierarchicalShaderDebug=true` | Report selected and active sections by level, refinements, pending meshes and draws. | Report the traversal shader's visited and rendered counts by level. |
| `-Dvoxy.enableShaderDebugPrintf=true` | The CPU renderer has no shader storage channel. A warning points to the hierarchy setting. | Read a node dump for the first invocation of each nonempty traversal level. The shared formatter accepts integer and floating-point shader arguments. |

The traversal reports start with the first nonempty sample and repeat every 120 such samples. Vulkan adds a 128-word print stream plus its counter to the existing statistics binding when requested. The stream is read asynchronously when its submission retires. Oversized messages are discarded. Debugging does not require enabling native shader printf or replacing the Vulkan device.

With both traversal settings off and the statistics overlay disabled, the renderer allocates no diagnostic buffer, adds no descriptor and makes no extra readback. GL 4.1 skips collection of diagnostic counts with the hierarchy setting off. These structural checks leave native frame-time measurements open.

## Reproduce

Use Java 25, the same dependency classpath as the [Vulkan checks](vulkan.md), an absolute `OSMESA_LIB` path and a Vulkan graphics and compute driver. The script compiles once and runs five isolated combinations on both backends.

```bash
bash tools/check-terrain-diagnostics.sh ../verification-26.4/parity-implementation/Voxy-evidence
```

Alternatively set `VOXY_TEST_CP` and omit the argument. With the Khronos validation layer selected, the Vulkan fixture enables debug utilities and checks label calls. Without it, the fixture tests the logging fallback. Both runs require the same mesh in the render queue over two dispatches. The GL fixture checks program label readback where available, absence of GL errors and CPU counts from known sections. No game data is required. Repeat on a physical Mac and desktop Vulkan device with Iris absent, disabled and active before treating these as device results.
