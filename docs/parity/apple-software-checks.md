# Apple software rendering checks for Voxy 26.4

With Iris absent, the `13880c95` package passed all three camera checks after waiting six frames for the restored view. The same three views on `1d5b0841` also passed at six frames. At three frames, `1d5b0841` showed missing terrain despite a normal exit and successful draw and depth checks. Two Iris runs reached their 720-second limits before a camera capture.

These runs used macOS's Apple Software Renderer, OpenGL 4.1 and GLSL 4.10. [CoreGraphics and Metal](../../../closure/continuation/native/current-display.log) exposed zero displays and zero Metal devices in this session. The [Cocoa probe](../../../closure/continuation/native/current-sdl.log) could not create a window. Hardware acceleration, window presentation and performance remain unverified for this package.

## What ran

- The [offscreen adapter](../../../closure/continuation/native/apple-offscreen.c) creates a CGL 4.1 core context, requests Apple's software renderer explicitly and checks its identity. The [test surface](../../../closure/continuation/native/timed-surface.c) redirects framebuffer zero to an RGBA8 and depth/stencil framebuffer for SDL's dummy window. Rendering calls, GLSL compilation, readback and frame completion use Apple's OpenGL implementation. The Java driver uses its existing OSMesa interface for these four context hooks. This route does not load Mesa.
- The [game harness](../../../closure/continuation/native/timed-game.py) copied each packaged JAR and world into a fresh disposable profile. The [results checker](../../../closure/continuation/native/verify-apple-game.py) checks the mod, route, camera, dimensions, screenshot set, terrain submission, positive depth samples and client shutdown. The images use a 427 × 240 window, half the usual software test dimensions on each axis. The reported times are process wall times under shared host load, so they are unsuitable for frame rate comparison.
- The [Mac hardware archive](../../../closure/continuation/native/history.log) contains six successful launch and capture trials from older revisions. The M1 Max ran Vulkan with Iris absent, disabled and active on `c88e9a2a`. The successful OpenGL runs were Iris absent and disabled on `93c5ba1e` and Unbound active on `18222d6c`. The latter also linked all six shader programs in accelerated CGL. All twelve shader sources from that check differed from the subsequent `2385215f` capture. Each historical result applies only to its original JAR.

## Earlier package checks

The [three-frame test](../../../closure/continuation/native/bare-307d50e0/apple-evidence.json) on `307d50e0` exited normally after 187.58 seconds. It submitted terrain and passed depth queries in all three views. The [restored view](../../../closure/continuation/native/bare-307d50e0/screenshots/check-restored.png) at eight chunks still lost part of the right hill. The [ridge check](../../../../runtime/RidgeCheck.java) counts horizontally adjacent pixels in a fixed region where at least one channel changes by four or more. It flags the hill when that percentage drops below 5%. The three-frame restoration scored 0.19% even though all 329 chunks were loaded.

A [24-frame check](../../../closure/continuation/native/recovery-72e1391d/excluded.txt) on `72e1391d` used all 40 of the [same GL 4.1 class files](../../../closure/continuation/native/packages.log). The driver saved the first two images and reached the longer wait. We interrupted it after 13 minutes in that step without a third capture. It is excluded from the results. The earlier test lacked per-frame progress logging, so the cause of the delay is unclear.

The next run recorded each return from `glFinish`, used [a 720-second deadline per client](../../../closure/continuation/native/timed-measured.py) and tested `1d5b0841`. The [JAR comparison](../../../closure/continuation/native/packages-1d5b0841.log) shows changes to the GL 4.1 code. Both the JAR and the restoration delay changed, so differences cannot be attributed to waiting longer alone.

## Package 1d5b0841

The package reports commit `1d5b0841fca5caf77874a0fd8fbbd840818736be` and SHA-256 `8ddda80fff306ff00550f49f06521f07cef118c4ddf084b29e98b13d1a46f846`. The bare run used `-Dvoxy.gl41=true` and excluded Iris. The camera stayed at (16.5, 170, 6.5), yaw 0°, pitch 20°. The driver hid the HUD and changed the render distance from eight to two and back to eight chunks.

The [six-frame restoration](../../../closure/continuation/native/recovery-1d5b0841/apple-evidence.json) completed in 320.13 seconds. The [log](../../../closure/continuation/native/recovery-1d5b0841/client.log) shows test completion, Voxy shutdown, GL context release and process exit 0. The [per-view audit](../../../closure/continuation/native/recovery-1d5b0841-audit.log) checks each draw and depth query before its capture, the exact wait, camera, number of chunks, dimensions and shutdown order. Five negative controls rejected incomplete or altered records.

| Capture | Chunks loaded | Frames waited | Wait (s) | Submitted faces | Depth samples | Right hill texture |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| [Eight chunks](../../../closure/continuation/native/recovery-1d5b0841/screenshots/check-ridge.png) | 329 | 3 | 21.89 | 47,732 | 45,387 | 40.48% |
| [Two chunks](../../../closure/continuation/native/recovery-1d5b0841/screenshots/check-short.png) | 49 | 3 | 7.84 | 18,160 | 35,070 | 40.38% |
| [Eight restored](../../../closure/continuation/native/recovery-1d5b0841/screenshots/check-restored.png) | 329 | 6 | 34.54 | 48,603 | 48,795 | 40.48% |

All three captures passed the [texture checks](../../../closure/continuation/native/recovery-1d5b0841/check-apple.csv). The restored right hill again matches the initial view on that one measure. The [comparison across revisions](../../../closure/continuation/native/restoration-1d5b0841.csv) flags both the two-chunk and restored images for review. The [input check](../../../closure/continuation/native/restoration-1d5b0841.log) confirmed 150 identical world and launcher inputs. Eleven GL 4.1 classes changed. The timing windows omit startup, screenshot work and world shutdown. The CGL trace records `glFinish` returns, which need not correspond one-for-one to rendered frames.

### Three versus six frames on the same JAR

A [second run](../../../closure/continuation/native/bare-1d5b0841/apple-evidence.json) restored the same eight-chunk view after three frames. It finished in 153.45 seconds and exited normally. The [image check](../../../closure/continuation/native/bare-1d5b0841/check-apple.csv) failed. The [restored hill](../../../closure/continuation/native/bare-1d5b0841/screenshots/check-restored.png) had just 0.19% texture, compared with 40.48% after six frames. Both runs reported 329 restored chunks, 48,603 submitted faces and 48,795 depth samples. These counts alone missed the visible gap.

The [comparison](../../../closure/continuation/native/waits-1d5b0841.log) verified 151 matching inputs, including the JAR. Only the requested restoration wait differed in the test scripts. Three frames took 5.93 seconds in the shorter run. Six took 34.54 seconds in the other. In the [pixel comparison](../../../closure/continuation/native/waits-1d5b0841.csv), the initial eight-chunk images passed the existing tolerance. The two-chunk images already diverged before the different waits, and the restored views also differed. A delay helped in this sample, but six frames is not a guaranteed threshold. A reproducible release test needs to check the images even after the game reports all chunks loaded.

## Package 13880c95

The [package comparison](../../../closure/continuation/native/packages-13880c95.log) verified commit `13880c95dbae817a7c232bbd0702017ccad9f55d` and SHA-256 `44bae4ba0d2f5a821a872f53d5642994d76f333b3eb8b49223c1fa80c43a0cf3`. Fourteen GL 4.1 classes changed or were added.

The [bare client](../../../closure/continuation/native-extra/recovery-13880c95/apple-evidence.json) ran in an isolated profile. Its [log](../../../closure/continuation/native-extra/recovery-13880c95/client.log) confirms all three screenshots, Voxy shutdown, GL context release and process exit 0 after 183.64 seconds. The [per-view audit](../../../closure/continuation/native-extra/recovery-13880c95-audit.log) passed all five negative controls. The [image check](../../../closure/continuation/native-extra/recovery-13880c95/check-apple.csv) accepted all three views.

| View | Wait | Loaded chunks | Submitted faces | Depth samples | Right hill texture |
| --- | ---: | ---: | ---: | ---: | ---: |
| [Eight chunks](../../../closure/continuation/native-extra/recovery-13880c95/screenshots/check-ridge.png) | 3 frames, 11.62 s | 329 | 47,732 | 45,385 | 40.48% |
| [Two chunks](../../../closure/continuation/native-extra/recovery-13880c95/screenshots/check-short.png) | 3 frames, 6.96 s | 49 | 18,160 | 35,070 | 40.38% |
| [Eight restored](../../../closure/continuation/native-extra/recovery-13880c95/screenshots/check-restored.png) | 6 frames, 18.67 s | 329 | 48,603 | 48,795 | 40.48% |

The two bare runs with a six-frame restoration had [151 identical input hashes](../../../closure/continuation/native/six-1d5b0841-13880c95.log). Only the JAR differed in the manifests. All three [image comparisons](../../../closure/continuation/native/six-1d5b0841-13880c95.csv) fell below the existing review threshold, with mean absolute RGB errors of 0.4059, 0.0002 and 0.0006 respectively. This compares two builds on one software renderer. It does not measure agreement with native Vulkan or accelerated GL.

## Iris and Unbound

The [HIGH profile](../../../closure/continuation/native/unbound-1d5b0841/client.log) used Iris 1.12.4 with Complementary Unbound r5.10.1 and `1d5b0841`. Iris reported zero changed options. The first in-world `glFinish` came 158.736 seconds after the preceding one. Voxy then reported 47,732 terrain faces, active pack lighting, shadow maps and water. These messages alone cannot establish a visible result. The client reached its 720-second deadline during the first terrain draw with no positive depth query or screenshot. The [inner launcher](../../../closure/continuation/native/unbound-1d5b0841/status.txt) recorded exit 124. The [exclusion note](../../../closure/continuation/native/unbound-1d5b0841/excluded.txt) also records an outer shell error after the timeout. The wrapper was edited while waiting for the client to finish. This run failed to establish gameplay with the default profile.

The [next test](../../../closure/continuation/native/verylow-13880c95/client.log) used `13880c95`. The [launcher](../../../closure/continuation/native/set-unbound-profile.py) read all 14 options from the pack’s VERYLOW preset and wrote them into a new disposable game folder. Iris confirmed VERYLOW with zero additional options. It saved nine overrides, omitting five values equal to pack defaults. The [preset check](../../../closure/continuation/native/preset-controls.log) verified the unmodified ZIP, checked both versions of the settings and rejected six altered inputs. This test targets a single eight-chunk view and changes both the package and the profile.

The last `glFinish` on VERYLOW came 108.397 seconds after the previous one. Voxy reported the same 47,732 submitted faces, shadow maps and water. The [client timed out](../../../closure/continuation/native/verylow-13880c95/status.txt) before another frame completed. The [timeout audit](../../../closure/continuation/native/timeout-checks.log) verified both JARs, both 720-second stops and both released save locks. Neither profile produced a positive depth result or a camera screenshot. Active Iris rendering remains unverified on this Apple software route. These timeouts do not identify the cause of the delay or predict hardware performance.

## Test fixture corrections

The original standalone [GL 4.1 test](../../src/dhTest/java/me/cortex/voxy/client/core/Gl41OffscreenTest.java) supplied a synthetic shader with a 64-byte matrix block but no bound uniform buffer. Apple's software renderer crashed inside `gleResetUniformBufferCachePointers` during this [test-only probe](../../../closure/continuation/native/early-ubo.log). Production pack lighting already supplied the buffer. The corrected test provides the matrix, checks the binding and restores the offscreen framebuffer. The same driver also [reused texture name 5](../../../closure/continuation/native/proof-apple.log) after resizing. The stereo test now checks both image sizes, the two distinct live names and retirement when the driver assigns a new name. The corrected fixture passed on [Apple software GL](../../../closure/continuation/native/apple-test.log), [Mesa GL 4.1](../../../closure/continuation/native/mesa--gl41.log) and [Mesa desktop GL](../../../closure/continuation/native/mesa--desktop.log) with the unmodified `2385215f` package.

## Reproduction

From the local source checkout with the verification archive present, use fresh output labels. Run each client separately. The three-frame trial flagged a missing hill in this session. Both Iris trials reached their time limits. The final command uses the separate hardware runner and needs a graphical session.

```sh
N=../closure/continuation/native
bash "$N/run-timed.sh" latest-recheck bare apple-six.steps 13880c95
bash "$N/run-timed.sh" recovery-recheck bare apple-six.steps 1d5b0841
bash "$N/run-timed.sh" short-recheck bare apple-short.steps 1d5b0841
bash "$N/run-timed.sh" unbound-recheck unbound apple-iris.steps 1d5b0841
bash "$N/run-timed.sh" verylow-recheck unbound apple-ridge.steps 13880c95 VERYLOW
python3 tools/parity-mac.py --run
```

The [native controls](../../../closure/continuation/native/native-controls.log) replayed six archived route records against their actual JARs and checked incorrect package and frame count inputs, unsuccessful SDL startup, one missing backend, no GPU and incomplete cross-backend comparisons. The complete native command still needs a graphical session with the package referenced by `current-package.json`.
