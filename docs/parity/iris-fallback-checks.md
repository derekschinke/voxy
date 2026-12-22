# Iris fallback and shader switching

A shader pack can draw the world without shipping a Voxy patch. The desktop OpenGL fallback on `2385215f` crashed on the first rendered frame with such a pack. Correcting the missing sky handle stopped the crash. Pixel checks then showed a second problem. The game completed its route but all three terrain samples at two chunks were empty.

## What failed and what changed

- In the [original crash](../../../closure/continuation/shaders/compute-probes/client.log), the frame graph represented an unallocated sky target with `ResourceHandle.INVALID_HANDLE`. Its `get()` method throws. [NormalRenderPipeline.java](../../src/main/java/me/cortex/voxy/client/core/NormalRenderPipeline.java) now uses the existing no-sky branch for either missing representation.
- The [sky-only fix](../../../closure/continuation/shaders/compute-sky.csv) completed six captures. Both [the initial two-chunk view](../../../closure/continuation/shaders/compute-sky/screenshots/check-plain.png) and the [restored view](../../../closure/continuation/shaders/compute-sky/screenshots/check-restored.png) contained the pack’s final-pass marker. All three terrain regions had 0.00% texture in both images.
- A [draw-time trace](../../../closure/continuation/shaders/compute-colour/client.log) recorded 104 calls with matching depth attachments and different color textures. On the first call the default texture was 8, the active color attachment was 3978 and both depth names were 9. These names apply only to this run. The old compositor sent terrain to a texture the pack did not display.
- [VoxyRenderSystem.java](../../src/main/java/me/cortex/voxy/client/core/VoxyRenderSystem.java) now checks the first draw buffer before the normal pipeline changes framebuffers. This only runs on desktop OpenGL with an active Iris pack and a bound framebuffer. The attachment must use the same depth texture, a compatible color type, a two-dimensional texture at mip zero and matching dimensions. If any check fails, the vanilla target remains selected. Packs with a Voxy patch keep their own output mappings.
- The [controlled build](../../../closure/continuation/shaders/compute-live.csv) over `2385215f` changed only the two class families above. It restored the left, right and hill texture readings to 48.42%, 53.72% and 49.60%. The [audit](../../../closure/continuation/shaders/audit.log) and [hash list](../../../closure/continuation/shaders/manifest.json) distinguish the initial failure, intermediate controls and packaged inputs.

## Packaged regression

The [driver](../../tools/check-iris-fallback.py) creates three original test packs in a disposable profile. The first has no Voxy files. The second includes only an opaque patch. The third adds a custom `gl_FragDepth` write and the masked-depth option. The sequence starts at eight chunks, switches to two, exercises both patches, returns to the unpatched pack and disables shaders. Each renderer runs 29 steps and saves six images.

The [image checker](../../tools/CheckIrisFallback.java) looks for a 26 × 24 cyan corner from the pack’s final pass. The two Voxy patches fill visible terrain with magenta when `vxRenderDistance` is positive and red otherwise. On patched views the checker requires more than 100,000 magenta pixels and fewer than 100 red pixels. On unpatched views there must be fewer than 100 magenta pixels. With shaders disabled the cyan marker must also disappear. For the unpatched and disabled two-chunk cases, the [ridge measurement](../../../../runtime/RidgeCheck.java) requires texture in each of three terrain regions. It counts adjacent horizontal pixel pairs differing by at least four levels in any channel. Each region must exceed 5%. This catches missing terrain at this camera. It cannot measure accurate lighting, water appearance or depth precision.

The table shows the unpatched left, right and hill texture percentages and the numbers of magenta pixels with each patch. Every image contains 409,920 pixels. Mesa llvmpipe rendered the desktop and GL 4.1 terrain paths on an OpenGL 4.5 context. The GL 4.1 selection uses CPU terrain meshing.

| Package and terrain path | Left | Right | Hill | Opaque patch | Custom depth |
| --- | ---: | ---: | ---: | ---: | ---: |
| [307d50e0 desktop](../../../closure/continuation/shaders/package-307d50e0/desktop/pixels.csv) | 50.16% | 53.68% | 49.60% | 232,282 | 233,788 |
| [307d50e0 GL 4.1](../../../closure/continuation/shaders/package-307d50e0/gl41/pixels.csv) | 50.51% | 48.99% | 51.75% | 231,442 | 231,442 |
| [72e1391d desktop](../../../closure/continuation/shaders/package-72e1391d/desktop/pixels.csv) | 48.42% | 64.92% | 50.12% | 234,059 | 241,884 |
| [72e1391d GL 4.1](../../../closure/continuation/shaders/package-72e1391d/gl41/pixels.csv) | 50.51% | 48.99% | 51.75% | 231,442 | 231,410 |
| [ef85c1b2 desktop](../../../closure/continuation/shaders/package-ef85c1b2/desktop/pixels.csv) | 48.42% | 64.98% | 50.17% | 234,088 | 233,500 |
| [ef85c1b2 GL 4.1](../../../closure/continuation/shaders/package-ef85c1b2/gl41/pixels.csv) | 50.51% | 48.98% | 51.75% | 231,442 | 231,442 |
| [1d5b0841 desktop](../../../closure/continuation/shaders/package-1d5b0841/desktop/pixels.csv) | 48.42% | 64.98% | 50.17% | 234,059 | 234,546 |
| [1d5b0841 GL 4.1](../../../closure/continuation/shaders/package-1d5b0841/gl41/pixels.csv) | 50.51% | 48.99% | 51.75% | 231,442 | 231,764 |
| [2fbaadae desktop](../../../closure/continuation/shaders/package-2fbaadae/desktop/pixels.csv) | 48.19% | 56.63% | 46.78% | 234,299 | 241,884 |
| [2fbaadae GL 4.1](../../../closure/continuation/shaders/package-2fbaadae/gl41/pixels.csv) | 50.51% | 48.98% | 51.75% | 231,442 | 231,442 |
| [13880c95 desktop](../../../closure/continuation/shaders/package-13880c95/desktop/pixels.csv) | 48.42% | 53.75% | 49.60% | 234,059 | 234,074 |
| [13880c95 GL 4.1](../../../closure/continuation/shaders/package-13880c95/gl41/pixels.csv) | 50.51% | 49.17% | 51.75% | 231,764 | 231,764 |

The [307d50e0 run](../../../closure/continuation/307d50e0-fallback.log), [72e1391d run](../../../closure/continuation/72e1391d-fallback.log), [ef85c1b2 run](../../../closure/continuation/ef85c1b2-fallback.log) and [1d5b0841 run](../../../closure/continuation/1d5b0841-fallback.log) passed all 48 initial captures. The [2fbaadae](../../../closure/continuation/2fbaadae-fallback.log) and [13880c95](../../../closure/continuation/13880c95-fallback.log) checks added 24 more, bringing the total to 72 passing captures across six packages. Each desktop log contained 39 OpenGL shader compiler warning messages. No run reported a GL invalid operation or an error-level renderer message. The [desktop warnings](../../../closure/continuation/shaders/package-72e1391d/desktop/client.log) covered implicit unsigned conversions and two SSAO variables. The [compute shader](../../src/main/resources/assets/voxy/shaders/post/ssao.comp) assigns `size` and `scale` before `computeAO` runs. The [GL 4.1 warnings](../../../closure/continuation/shaders/package-72e1391d/gl41/client.log) concerned `vxAtlasUV`. Each of the first two GL 4.1 runs recorded 11 warnings. After explicit initialization, both [ef85c1b2](../../../closure/continuation/shaders/package-ef85c1b2/gl41/client.log) and [1d5b0841](../../../closure/continuation/shaders/package-1d5b0841/gl41/client.log) recorded zero GL 4.1 shader compiler warnings.

## A real pack without a Voxy patch

[Complementary Reimagined r5.6.1](../../../closure/continuation/shaders/real-72e1391d/inputs.sha256) has no Voxy files. With its default High profile, [the eight-chunk view](../../../closure/continuation/shaders/real-72e1391d/screenshots/check-ridge.png) shows near terrain but misses the sampled right hill. At [two chunks](../../../closure/continuation/shaders/real-72e1391d/screenshots/check-short.png), the camera sees only sky. Iris confirms the active pack at both distances and Voxy uses the desktop normal pipeline. The [client](../../../closure/continuation/shaders/real-72e1391d/client.log) completed all 13 steps. The [image check failed](../../../closure/continuation/shaders/real-72e1391d/pixels.csv).

The pack enables Border Fog by default. Its `shaders/lib/common.glsl` uses `far` for `renderDistance` without Distant Horizons. The overworld branch of `DoBorderFog` in `shaders/lib/atmospherics/fog/mainFog.glsl` uses `1 - exp(-3 * (distance / renderDistance)^16)` as its sky blend factor. The pack’s English settings recommend disabling Border Fog below eight chunks.

For the [second run](../../../closure/continuation/shaders/real-72e1391d-border-off/client.log), a fresh disposable profile added only `BORDER_FOG=false` in a separate `.zip.txt` file. The [input manifest](../../../closure/continuation/shaders/real-72e1391d-border-off/inputs.sha256) retained all 157 entries from the first run. Both used the same original ZIP, `72e1391d` JAR, driver, world, route and camera. [Visible detail](../../../closure/continuation/shaders/real-72e1391d-border-off/pixels.csv) returned in every sampled region. Each log contained 92 OpenGL compiler warning messages.

| Border Fog | Chunks | Left | Right | Hill |
| --- | ---: | ---: | ---: | ---: |
| [Default](../../../closure/continuation/shaders/real-72e1391d/screenshots/check-ridge.png) | 8 | 36.72% | 28.79% | 0.02% |
| [Default](../../../closure/continuation/shaders/real-72e1391d/screenshots/check-short.png) | 2 | 0.01% | 0.01% | 0.00% |
| [Disabled](../../../closure/continuation/shaders/real-72e1391d-border-off/screenshots/check-ridge.png) | 8 | 56.78% | 45.28% | 23.19% |
| [Disabled](../../../closure/continuation/shaders/real-72e1391d-border-off/screenshots/check-short.png) | 2 | 41.94% | 36.76% | 16.17% |

The 26.4 fallback leaves Border Fog under user control. These measurements establish terrain visibility with this pack and setting. They do not establish lighting or material parity with a pack that supplies its own Voxy fragment programs. The 26.3 reference `1db539c0` selects its normal pipeline when patch data is absent and has no border-fog adapter. That observation comes from source inspection. We did not run this pack on 26.3.

### Does the forest line persist?

The first two-chunk view with Border Fog disabled contains a straight dark line across the right forest and a detached block of leaves near the skyline. The [longer route](../../../closure/continuation/shaders/real-72e1391d-border-off-long/test.steps) added two later views without moving the camera. The [input manifest](../../../closure/continuation/shaders/real-72e1391d-border-off-long/inputs.sha256) differed only in `test.steps`. All three two-chunk captures used the same 49 loaded chunks.

The line appeared again after [24 requested frames](../../../closure/continuation/shaders/real-72e1391d-border-off-long/screenshots/check-short.png). Both artifacts cleared by [36](../../../closure/continuation/shaders/real-72e1391d-border-off-long/screenshots/check-mid.png) and stayed clear at [60](../../../closure/continuation/shaders/real-72e1391d-border-off-long/screenshots/check-late.png). The waits exclude any extra frames spent checking the pack and saving images. This is consistent with terrain detail arriving after a distance change. It leaves a visible transition during loading.

The [line measurement](../../../closure/continuation/shaders/FrameRegions.java) compares the darkest of seven center pixels against the mean of four neighboring pixels, averaged over rows 265 to 404. Larger values indicate a darker line. Parallel samples sit 20 pixels to either side. The [results](../../../closure/continuation/shaders/frame-regions.csv) are in luma units on a 0 to 255 scale.

| Requested frame waits | Left sample | Forest line | Right sample |
| --- | ---: | ---: | ---: |
| 24 | 7.16 | 24.20 | 5.50 |
| 36 | 8.73 | 9.20 | 6.63 |
| 60 | 9.22 | 9.39 | 8.81 |

The sampled [right hill texture](../../../closure/continuation/shaders/real-72e1391d-border-off-long/pixels.csv) rose from 16.31% to 38.57% to 50.21%. The forest line cleared before the hill reached its final observed level of detail. This route does not establish a universal frame threshold.

## Photon and Apple software checks

[Photon v1.3b](../../../closure/continuation/shaders/photon-307d50e0/client.log) on `307d50e0` exercised a different patch layout. The GL 4.1 terrain path bound opaque target 1 and translucent targets 13 and 16, including water. The original ZIP was unchanged. A [separate option file](../../../closure/continuation/shaders/photon-307d50e0/game/shaderpacks/photon_v1.3b.zip.txt) disabled `SH_SKYLIGHT` for the software renderer’s shared memory limit. An earlier [default profile](../../../../runtime/round2-photon/client.log) failed to link because it needed 36,860 bytes and the device exposed 32,768. All [three views](../../../closure/continuation/shaders/photon-307d50e0.csv) passed at eight, two and eight chunks. The log contained 169 shader compiler warning messages and no error-level renderer message.

The [Apple Software Renderer](../../../closure/continuation/shaders/apple-aux.log), GL 4.1 and GLSL 4.10, compiled and linked all four additional vertex and fragment pairs. The [inputs and logs](../../../closure/continuation/shaders/apple-aux/hashes.json) identify the synthetic opaque and custom depth sources captured from `2385215f` and the Photon [opaque](../../../closure/continuation/shaders/apple-aux/photon-opaque.log) and [water](../../../closure/continuation/shaders/apple-aux/photon-water.log) sources from `307d50e0`. Each reported an unused vertex output. Photon exposed five active sampler elements for opaque terrain and eight for water. These link checks do not exercise native GPU drawing.

## Repeating the checks

The relative evidence links assume the surrounding verification workspace. From the source checkout, supply Java 25 in `JAVA_HOME`, a loadable `OSMESA_LIB`, Python 3 and the [offscreen kit](../../../../runtime/packaged-run.sh). The kit expects its original directory layout, the matching Gradle libraries and game assets, Fabric, Sodium, Iris 1.12.4, the test driver and a ridge world. The runner uses macOS shell utilities. Choose a new output directory on each run.

```sh
python3 tools/check-iris-fallback.py ../../runtime \
    ../closure/combined/voxy-26.4-13880c95.jar \
    ../closure/continuation/shaders/repeat-13880c95
```

The synthetic check needs no external pack. The [unpatched pack runner](../../../closure/continuation/shaders/unpatched.py) and [Photon runner](../../../closure/continuation/shaders/photon.sh) require the corresponding local ZIPs. These local scripts use the verification host’s JDK and Mesa paths. For the paired runs, set `REIMAGINED_ZIP` to the original r5.6.1 ZIP. The first command should exit with `empty terrain` at this camera. The second adds the option in the new test profile. The third repeats that setting with the [longer sequence](../../../closure/continuation/shaders/unpatched-long.py).

```sh
python3 ../closure/continuation/shaders/unpatched.py 72e1391d repeat-stock "$REIMAGINED_ZIP"
python3 ../closure/continuation/shaders/unpatched.py 72e1391d repeat-border-off "$REIMAGINED_ZIP"
python3 ../closure/continuation/shaders/unpatched-long.py 72e1391d repeat-border-off-long "$REIMAGINED_ZIP"
```

The [review script](../../../closure/continuation/shaders/review-packaged.py) checks the client JARs against their recorded SHA-256 values and embedded revisions, verifies routes and image results and confirms the software linker inputs. See the [review](../../../closure/continuation/shaders/packaged-review.log) and [evidence hashes](../../../closure/continuation/shaders/packaged-hashes.json).
