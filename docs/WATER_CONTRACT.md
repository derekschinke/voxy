# Water contract, branch `port/26.4`

What a LOD water pixel must be. Every experiment is judged against this file and
nothing else, so a candidate is never rejected "on sight" twice.

## The rule

A LOD water pixel stands in for a vanilla water pixel that the player cannot see
because it is past the vanilla render distance. So it must read like the vanilla
water at **the same distance from the camera**, not like the water at the camera.

Vanilla water, measured on `port/26.4`, render distance 16, clear weather, day:

| where | colour |
| --- | --- |
| near water, about 40 blocks, bed visible | `(34, 48, 109)` |
| far water, about 250 blocks | `(84, 104, 179)` |
| sprite colour alone, no blend | `(84, 105, 180)` |

The far water reads as the sprite colour alone. That is the whole target: at LOD
range the bed is 30 blocks down, so the sheet is the sprite colour and little
else.

## Cases

1. **The seam, 256 blocks.** The last vanilla water and the first LOD water meet
   on one line. The LOD colour there must be the vanilla colour at 256 blocks, to
   within 2/255 per channel.
2. **Just behind the seam, 256 to 320 blocks.** Same rule as case 1. No step
   bigger than 2/255 between two neighbouring rows.
3. **Open sea, past 320 blocks.** The sheet is the sprite colour, tinted by the
   biome. The bed may show only where it is shallower than the water column.
4. **A bank shallower than the column.** The bed must show through, dark, the way
   vanilla shows it. A flat sheet over a bank is a fault.
5. **Every water pixel** must be drawn by the translucent pass. Hole count at the
   eye-level pose: 2 dark pixels, from above: 0. These are the reference numbers
   of the port and must not grow.

## What the water may not do

- No synthetic alpha that replaces the sprite alpha without a reason written
  here. `quads.frag` used `WATER_LINE_ALPHA 0.92`, `WATER_SEE_ALPHA 0.55`,
  `WATER_DEEP_ALPHA 0.95` and a floor of `0.90`; at 0.92 to 0.95 the sheet is
  nearly opaque, so it hides the bed and reads pale. That is what a player sees
  as "water that covers the sea".
- No border colour mixed in over a band of blocks. It trades one step for another.
- No fog on the LOD water while the vanilla water next to it has none.

## What was wrong, 2026-12-14

The water was blue and opaque. Two faults, both found and fixed:

1. **The water was drawn twice.** `voxy.waterInOpaque` defaulted to `true`, so
   every water section also went out as a plain opaque command, and the opaque
   shader forces `colour.a = 1.0`. That copy hid the translucent one, the bed
   included. Measured: with the copy on, the frame did not change when the
   translucent pass drew the water at alpha 0. The default is now `false`.
2. **The synthetic alpha replaced the sprite alpha.** The ramp 0.92 to 0.95 read
   as nearly opaque. The sprite alpha (180/255 = 0.706) is now the default, and
   `-Dvoxy.waterVanilla=false` brings the ramp back.

With those two fixed the water was translucent, but a grid of tiles showed on
it. Cause: every water quad grows `FLUID_EDGE_EPSILON` cells past its own cells
to close the cracks, so two quads overlap on that band and the band blended
twice. The depth compare cannot separate them, they land within one depth unit
of each other. The translucent pass now uses the stencil to allow one blend per
pixel: the first fragment of a pixel turns the stencil from 1 to 2, later
fragments fail. The growth stays, so the cracks stay closed.

Known limit of that fix: two water sheets one behind the other (a fall behind a
surface) can show only the first one drawn.

Since PKG-14 the rule holds among fluid quads only. The translucent quads are
drawn in two passes over the same draws: fluid quads first, one blend per pixel,
then every other translucent quad (ice, glass, slime and the rest), blended on
every layer and sorted far to near within each section. The second pass tests
the stencil for 1 or more, so it still draws where the fluid pass turned the
stencil to 2. Ice on water, glass in front of water and stacked glass floors
show every layer. A non-fluid translucent surface behind a water surface fails
the depth test and is hidden (glass on the sea floor seen from above).

Since PKG-15 a fluid face is drawn from the front only, as Sodium draws it.
Where Sodium also draws the face facing inward (an open surface seen from
below), the mesher writes an inward copy of the face, quad bit 42, drawn only
from behind. The rule follows Sodium: no copy where the block in front shows
the fluid overlay texture (ice, glass, leaves), and a bottom face gets one only
where the block below has the same fluid beside it. The copies are fluid quads,
so the fluid pass still blends one of them per pixel and the overlap band does
not blend twice from below either. Water under ice gets no copy, so from under
the water the ice shows, as in loaded chunks. The test for the top face uses
the lowered surface height, so a camera between the surface and the top of its
cell (in a boat, swimming) still sees the surface from above.

Since PKG-16 neither colour pass writes depth. Quads are sorted only within one
face direction, so a nearer face of another direction can be drawn first; with
depth writes on, the farther face failed the depth test and was lost. A third
pass draws every translucent quad again with colour writes off and writes the
nearest translucent depth, which the composite needs. Its stencil test passes on
1 or more and writes nothing, so it also covers the pixels the fluid pass turned
to 2. The stencil alone now keeps the water overlap band to one blend; the
strict depth compare of the fluid pass tests against opaque terrain only. One
change of look: a non-fluid translucent surface behind a water surface (glass
on the sea floor seen from above) is no longer hidden. It is drawn after the
water, so it blends over it; loaded chunks put the water in front. FIX-B
draws it behind the water again (see "Glass and ice behind water").

Since FIX-C only a translucent fluid grows past its cells. Lava is an opaque
model (layer SOLID, model flag 4 not set), so it is drawn by the opaque terrain
pass and never reaches the fluid pass, the inward copies or the far-to-near
sort. Grown, it drew a lava fall 3 blocks wide as 7 blocks wide; it now keeps
its exact cells, as on the OpenGL port. Water keeps the growth with the same
values, so the cracks stay closed. Without the growth, the band between a lava
surface (dropped below the top of its cell) and the stone rim beside it was
open, because the lava culled the rim face. A fluid now culls no neighbouring
face, as in vanilla. A face lit by an emitting block also takes that block's
emission as its block light, as vanilla does (`LightCoordsUtil.getLightCoords`).
With settled light this changes nothing, because the stored light of a lava
block is already 15. It keeps the rim face lit when a section was ingested
before the light engine caught up: a block change on a section border ingests
that section at once (`MixinClientLevel.setBlocksDirty`). In the first FIX-C
game tests the rim face came out black, and the far corner of the lake showed
a strip of rim. Both came from the LOD data of those runs, which was ingested
soon after the lake was filled. Once the lake was ingested again after its
light settled, neither showed, with or without the emission rule; the strip was
gone even with the build that had shown it. Water's metadata is unchanged by
this: a translucent model never culled its neighbours.

The growth also covered bands on a lava fall. The shader drops the top edge of
every fluid face below the top of its cell, and the mesher makes no face
between two fluid blocks. So wherever a side face ended below more of the same
fluid, a band as tall as the drop (1/8 block at the nearest level, 1 1/8 above
it) stayed open: at the top of a fall, at each section border and merge limit
inside it, and at its foot, where it meets a lower lava surface. Vanilla fills a
fluid block to its top when the block above holds the same fluid
(`FlowingFluid.getHeight`). The mesher now marks such a side face (quad bit 44,
`SAME_FLUID_ABOVE`), and the shader keeps its top edge at the top of the cell.
At the foot, a block with the same fluid above gets a side face toward each
block of that fluid beside it that has none above; it closes the band above the
lower surface, and below that surface it lies inside the fluid. Only an opaque
fluid gets either. Water keeps its growth, which covers these bands, and its
quads stay as they were.

## The surface height, 2026-12-14

Two more faults, both from the same code, and both confirmed fixed in game:

1. **The surface height followed the quad span.** `getQuadCornerPos` read the
   quad's size bits as four corner heights and applied `(height-1)*lodScale`.
   Those bits hold the merged length and width, so the surface moved with the
   size of each merged quad: the sheet stepped from cell to cell.
2. **The side faces were stretched.** The same line applied `lodScale` to the
   height, so a water wall at a far level grew by up to 7 blocks. At the horizon
   those stretched walls read as dark stripes.

The surface is now dropped by a fixed distance in blocks, never scaled:
`FLUID_SURFACE_DROP_NEAR` 0.125 at the nearest level, `FLUID_SURFACE_DROP_FAR`
1.125 above it. Both land on y 62.875 for a sea at block 62, so the sheet is flat
and continuous across every LOD ring. The top edge of a side face uses the same
drop, so the wall meets the sheet.

Known limit: the far drop assumes the surface cell tops out at 64, which is true
for a sea at 62. Water at an odd block height keeps its true height at the
nearest level, and can sit one block off farther out. It stays flat, with no
step between two far rings.

## The one experiment that decides

`-Dvoxy.waterVanilla=true` (in `quads.frag`, define set by `VkTerrainRenderer`)
draws the LOD water with the sprite colour and the sprite alpha, and nothing
else: no synthetic alpha, no depth tint, no border colour.

Read the result against the cases above.

| what you see | what it means | next step |
| --- | --- | --- |
| the sea reads like the vanilla water, seam gone | the synthetic alpha and tint were the fault | delete them, keep the sprite path |
| the sea is darker and banded, seam still there | the sheet has no bed behind it at LOD range | mesh the bed, or keep a floor and accept the cost |
| the frame does not change at all | the shader block is not reached by the pixels you look at | find the pass that draws those pixels first |

The test is only valid if the frame changes. A build where the picture is the
same with and without the switch answers nothing, so check the log line
`Voxy water: vanilla reference, sprite colour and sprite alpha` first.

## Glass and ice behind water, FIX-B, 2026-12-17

Since PKG-16 a non-fluid translucent face behind a water surface (glass on the
sea floor, the submerged side of sea ice, glass above the surface seen from
under water) was drawn after the water and blended over it, so it showed bright
through the sea. Loaded chunks dim it by the water in front. Since FIX-B the
translucent quads are drawn in five passes, in one render scope:

1. **Water depth.** The fluid quads, with no colour, write the nearest water
   depth where the water is in front of the opaque LOD terrain, and set stencil
   bit 2 there.
2. **Other quads behind the water.** The other translucent quads blend where
   bit 2 is set, at or behind that water depth. The depth buffer now holds the
   water depth, so the fragment shader drops a fragment that the opaque terrain
   hides, using a copy of the opaque depth. A compute pass
   (`copy_opaque_depth.comp`) makes the copy before the scope, because Vulkan
   has no copy from a depth image to a colour image before
   `VK_KHR_maintenance8`.
3. **Nearest water.** The fluid quads blend where they reach the stored water
   depth. The first one sets stencil bit 4 and later ones fail, so the water
   still blends once per pixel and the grid of tiles does not come back. This
   pass moves its fragments a little closer before the compare: 16 last-bit
   steps plus the depth change across one pixel. The grown quads of one sheet
   overlap in one plane, and each has its own light. Without the bias, rounding
   chose the face, and the shading of the water under the test field platform
   changed. With it the first face drawn takes the blend, as before. The bias
   is on this pass only, so the stored water depth stays exact.
4. **Other quads in front of the water.** The PKG-16 pass with its strict depth
   test, unchanged.
5. **Depth of the other quads**, with no colour, for the composite.

`gl_Position` is invariant in the Vulkan vertex shader, so passes 1 and 3
compute the same depth for the same quad.

The cost is in the `voxy.translucentBehindWater` row below: 0.15 to 0.21 ms of
GPU time a frame. Each pass already skips the quads of the other kind in the
vertex shader (`isDrawnByTheOtherPass` in `quads3.vert`), so no further split
of the draws was made for that cost.

One more change of look: where a water side face and the surface cover one
pixel at clearly different depths, the nearest one now takes the blend; before,
the first one drawn did. The water face debug view showed side faces under the
edge of an ice plate through the ice before, and no longer does.

## The chunk bound, FIX-D, 2026-12-18

The chunk-bound image holds, per pixel, the farthest depth of the boxes of the
loaded sections that Minecraft draws (`VkBoundRenderer`). The terrain fragment
shader drops a LOD fragment nearer than that depth, because Minecraft draws the
same place itself. Since commit `a8cca2a2` the Vulkan port defined
`VOXY_WATER_SKIP_BOUND` in every translucent pipeline, and in a translucent
pipeline that define skipped the test for every fragment, so glass and ice
skipped it as well as water. The OpenGL port never defined it.

**The band.** With Improved Transparency on, Minecraft draws its water after
Voxy. Where a ray crosses loaded water but reaches the sea bed past the loaded
edge, Voxy draws its sea bed, and the LOD water drew a second water layer over
it before Minecraft's own: a light band along the loaded edge. Since FIX-D every
translucent quad takes the test, as the opaque quads do. Mean colour at the
r3-high view, render distance 8, the band at x 820 to 880 and y 575 to 615, the
loaded water below it at y 645 to 690:

| | band | loaded water below |
| --- | --- | --- |
| before (`voxy.translucentSkipBound=all`) | (52.4, 86.8, 152.9) | (48.4, 76.4, 128.6) |
| FIX-D | (46.1, 73.7, 122.0) | (48.4, 76.5, 128.3) |

The band no longer reads lighter. It stays darker than the loaded water below
by 2 to 6 per channel: Minecraft's water lies there over the LOD sea bed (cause
of the rest not checked). At render distance 2 the band covered most of the
view, and it is gone.

**Improved Transparency off.** Minecraft 26.4 normally draws water inside its main
pass. The water wrote depth before Voxy could draw the distant seabed. At the
loaded edge, the water showed sky through it. Changing the chunk bound did
little here (largest change in a 40-pixel block mean of 1.9).

On Vulkan, `MixinTerrainRenderPasses` now defers the classic transparency draw
until the main pass closes and Voxy draws. The new pass loads the existing
colour and depth images and binds Minecraft's default uniforms and water mask.
Improved Transparency already draws after Voxy and keeps its original passes.
Set `voxy.debugRecordAfterMainPass=true` to reproduce the old order.

At six chunks on the M1 Max, the largest difference between the mean RGB
channels of the band and adjacent loaded water fell from 71.8 to 1.1 out of
255. It measured 1.2 with Improved Transparency on and 1.3 after switching
it off again. The 32-chunk reference measured 0.9.

**Glass and ice.** They take the test too. A glass pane at the loaded edge,
render distance 8: with `voxy.translucentSkipBound=all` its LOD copy blended
under Minecraft's pane and turned it bluer, (76.1, 85.1, 122.0) against
(83.2, 74.3, 110.2) with `water` or `none`. An ice sheet at the loaded edge did
not change (largest change of a 40-pixel block mean: 2.4).

**Far water is not lost.** Commit `a8cca2a2` gave the reason for the skip as
far water lost at grazing angles: the box of the vanilla sea would cover
everything behind it up to the horizon. It cannot: the bound is the depth where
a ray leaves the last loaded box, and LOD water past the loaded edge lies
beyond that point on the same ray, so it passes the test as the opaque terrain
there does. The fork's own probe pictures agree. With the test on (`ba4a8304`),
magenta LOD water shows only along the far edge of the loaded sea and on a
water pillar, 3,291 pixels outside the toast; with water skipping the test
(`88790428`), magenta stripes cover the loaded sea, 42,729 pixels, which is the
LOD water under Minecraft's. Commit `4ec767b1` notes that the probe band seen
from 200 blocks covered 92 to 237 blocks, inside the loaded range, so it never
measured the far sheet; the far sea was missing then for other reasons (fog
cut at 256 blocks, missing far world data, translucent pipeline and sort
faults). The fork's test world is not on this Mac, so FIX-D repeated the poses at
the r3 sea of the test world (render distance 8 and 16, the same pitch of
-10, from 100 and from 200 blocks up, and at swim height) with
`voxy.debugWaterTint=true`. In every view each magenta pixel drawn with the
test was also drawn without it (0 pixels the other way), the rows past the
loaded edge were identical, and the test removed only rows of loaded water:
130,266 pixels at the a8cca2a2 pitch, 33,727 at swim height, 23,243 from
200 blocks up.

**The vanilla surface.** Vanilla still water tops out at 62.888 (8/9 of a block
less 0.001, Sodium's `DefaultFluidRenderer`); the LOD surface is at 62.875. Seen
from below, a ray can meet the LOD surface just inside the loaded edge, where
the test drops it, and the vanilla surface just outside, where Minecraft has no
water. The first build of FIX-D showed that as a line one pixel high along the
edge, at render distance 2 under water (scene l). For a fluid top face the test
now uses the point where the same ray meets the vanilla surface
(`chunkBoundClipDepth` in `quads3.vert`, `VANILLA_FLUID_SURFACE_ABOVE_LOD` in
`fluid.glsl`), and the line is gone: with `voxy.debugWaterTint=true` the
magenta LOD water starts on the row where Minecraft's water ends, with
Improved Transparency on and off. Under water with Improved Transparency on,
the rule before FIX-D drew the LOD surface over the whole loaded surface seen
from below (705,041 magenta pixels more than with the test).

**One test for every pass.** The five translucent passes test the depth the
vertex shader computes (`clipDepth`), so the depth bias of the nearest water
pass cannot make it keep a fragment that the water depth pass drops.

**The earlier order under three switches.** With `voxy.debugNoDepthTest`,
`voxy.debugWaterNoCull` or `voxy.waterDepthEqual`, passes 2 and 4 could both
blend a non-fluid face at the water depth, so these switches draw the PKG-16
order.

## Glass, panes and the alpha test, FIX-E, 2026-12-18

**Glass stays translucent.** Vanilla marks glass, stained glass and their panes
`force_translucent`, so their quads are in the TRANSLUCENT layer although the
glass texture has fully clear texels. The bakery now returns the flag
`TRANSLUCENT_LAYER_SHOWS` (bit 32) when a
translucent-layer quad drew a pixel that no opaque pixel hides, and
`ModelFactory` keeps such a model translucent. In `quads.frag` a non-fluid
translucent fragment is dropped where the mipped alpha is below 0.01, the
Sodium value. Fluids keep their own test.

**Faces between panes and bars (PKG-18).** A face whose pixels lie more than
1/16 inside the block is marked in the face metadata (bit `0x10`). Such a face
is kept between two equal self-culling blocks, and it is baked again without
the quads that cull against that face, so the arm that ends at the shared face
is not drawn twice. Iron bars are cutout and follow the same rule. FIX-F widens
the rule, see below.

**Cutout coverage at range.** `quads.frag` now tests the mipped alpha against
0.5 instead of the level 0 alpha. `MipGen` scales the alpha of each alpha
tested face at mip levels 1 to 3 so that the share of the face that passes the
test stays as it is at level 0, the method of vanilla's `MipmapGenerator`
(binary search of the scale, then `alpha*scale + bias + 0.025`). Voxy applies
it per baked face and follows the sprites of the model's cutout quads: if one
of them uses the `strict_cutout` strategy (poppy and other flowers, mushrooms,
amethyst buds), the share is measured at alpha 0.3 instead of 0.5, and the
largest `alpha_cutoff_bias` of them (0.1 for kelp, cactus and tripwire) is
added. Poppies then fade out at range as they do in loaded chunks. `MipGen`,
`ModelFactory` and `quads.frag` are shared with the OpenGL path, so the change
applies there too.

**No SSAO on models without ambient occlusion.** Loaded chunks draw no ambient
occlusion on a model that turns it off (`"ambientocclusion": false`: iron
bars, panes, plants, rails, ladders, torches) or on a block that gives light.
The bakery now returns `USES_AMBIENT_OCCLUSION` (bit 16) from the model parts,
`ModelFactory` sets model flag 64 for blocks that Sodium lights smoothly (the
block rule of the OpenGL port; fluids are left for PKG-17), and `quad_util.glsl`
marks a pixel for SSAO only with that flag. Before, SSAO darkened a dense field
of iron bars at LOD range by about 0.1 of the loaded brightness. Such pixels
also no longer darken their neighbours in the SSAO pass. Shared with the
OpenGL path.

## Stacked panes and bars, and the fog in far measurements, FIX-F, 2026-12-18

**Edges between stacked panes and bars.** The up and down faces of pane and
iron bar models (the 2 pixel wide `edge` strips at y 0 and 16, or 0.001 and
15.999 for bars) have no cullface in the vanilla 26.4 models, so Sodium draws
them between two stacked panes or bars. Since FIX-F the bit `0x10` also marks a
face whose quads without a cullface lie on the face (deepest pixel less than
half a pixel inside), and `ModelQueries.faceShowsNextToEqualBlock` keeps such a
face between equal blocks. The face is baked from those quads only. Quads
without a cullface deeper inside the block that the first bake hides, such as
the inner cubes of honey (one pixel inside) and slime, stay out, so those blocks
stay flat as decided.

The rule only matters for a model that culls itself on all six sides
(`ModelQueries.cullsSame`). A pane or iron bar does so only when it connects on
all four sides (`IronBarsBlock.skipRendering`, 26.4: a side is skipped only
when both blocks connect across it). A straight pane or bar wall never had
that bit, so the faces between its stacked panes were meshed before FIX-F too.
The rule therefore changes only the up and down faces of panes and bars
connected on all four sides: the crossings of walls and the inside of a block
of panes or bars.

How many layers loaded chunks blend: every front-facing quad, with Improved
Transparency on (Minecraft's order-independent transparency, which adds the
absorbance of each layer) and off (Sodium sorts and blends each layer). The
rd32 pictures of the air grids with it on and off differ by at most 0.01 of the
luma in every measured block (0.02 for the clear pane block from above, near).
The LOD now also blends one pane layer per join from above: the down face of
the upper pane faces away and, being translucent, is dropped from behind
(`quads3.vert`).

Measured 2026-12-18 on the M1 Max, Improved Transparency on, luma as a share of
loaded chunks (rd32), before and after FIX-F. "Before" is the FIX-F jar with the
old rule switched on at bake time (a switch the final jar no longer has); "same fog" is with
`voxy.debugFogUnstretched`:

| view | red pane wall (walls unaffected, crossings only) | red pane block | bars field | clear pane wall (walls unaffected, crossings only) | clear pane block |
| --- | --- | --- | --- | --- | --- |
| above, far (rd8), same fog | 0.93 to 0.94 | 0.95 to 0.97 | 0.95 to 0.95 | 0.99 to 1.01 | 1.11 to 1.14 |
| above, near (rd2) | 0.80 to 0.82 | 0.82 to 0.85 | 0.78 to 0.79 | 0.90 to 0.93 | 0.99 to 1.06 |
| below, near (rd2) | 1.07 to 1.06 | 0.97 to 0.94 | 1.07 to 1.07 | 1.13 to 1.12 | 1.15 to 1.12 |
| above, near (rd2), same fog, after only | 0.94 | 0.97 | 0.93 | 1.01 | 1.10 |

The near rows without the switch come from two runs (the experiment run and the
final run); the far row and the switch rows each come from one run. In the wall
columns the rule changes only the crossings, so their changes of 0.01 to 0.03
are within noise. Most of the rest of the gap is the fog (next paragraph): with
the same fog the red panes read 0.94 to 0.97 near and far. The near pictures from below have
a lighter sky behind the LOD than behind the loaded chunks, so most blocks there
read above 1. The models of the cutout platform (FIX-E table) moved by at most
0.02.

**Fog in far measurements.** Minecraft's clear-air fog does not depend on its
render distance (in the overworld it ends at 1024 blocks), while the LOD stretches
it to Voxy's distance (PKG-21). At about 220 blocks the LOD at render distance 8
therefore gets much less fog than loaded chunks at render distance 32, and a
dark model reads darker against loaded chunks than a light one. At the v1 view
every region of the LOD picture follows one line: luma with the switch = 0.762
x luma without + 48.1, a fog share of about 0.24 toward a fog luma of about 202.
`voxy.debugFogUnstretched` gives the LOD Minecraft's own clear-air fog, so the
two can be compared at equal fog. At the FIX-E far view (v1) it moved stone from
0.93 to 0.99, iron bars from 0.72 to 0.94, short grass from 0.74 to 0.96 and
leaves from 0.55 to 0.97.

**Iron bars and short grass at far range: open.** FIX-E made both darker than
loaded chunks at equal fog. Measured 2026-12-18 at the v1 view with
`voxy.debugFogUnstretched`, the pre-FIX-E code rebuilt with that switch beside
the current code, as a share of loaded chunks:

| model | before FIX-E | after FIX-E and FIX-F |
| --- | --- | --- |
| 4x4x2 block of iron bars | 1.00 | 0.94 |
| 4x4 patch of short grass | 1.02 | 0.96 |

Without the switch the same pictures read 0.80 and 0.72 (bars) and 0.82 and
0.74 (grass), so the fog does not explain the drop. It comes from the alpha
test on the mipped alpha: in the FIX-E experiments, the bars block read 1.01
with `MipGen`'s coverage scaling turned off, but the bar walls of the test
field (scene e) then read 1.11 instead of 0.98. At v1 the faces use mip level
3, where a face has 2x2 texels. Put through `MipGen` (a model of it run on the
16x16 textures), the bars face becomes a checkerboard of two passing texels (alpha 0.58) and
two failing ones (0.48), and the grass face a passing lower half under a
failing upper half. A probable cause, not proven: in a block or a patch the
faces behind then fill the holes of the front face, where loaded chunks keep
some gaps.

Two changes were tried in one run and left out. Capping the mip level of the
alpha test at 2 (the colour keeps its level) gave bars 0.98, grass 1.00 and
fences 0.99 (from 1.07) at v1, but rails went from 0.98 to 0.94 at v1, and at
the steep view (v2) fences from 0.91 to 0.87 and cobweb from 0.89 to 0.86; the
bar walls of the test field went from 0.98 to 1.01 and the other models of the
platform moved by at most 0.01. Capping it at 1 gave bars 1.02 and grass 0.99
but fences 0.87 at v1, the value before FIX-E, and moved ladders, rails and the
bar walls by 0.03 to 0.06. The steps and the switch used are in the FIX-F notes
(`steps-fixf2-experiments.txt`, `fixf2-experiment-switch.patch`).

ModelFactory, ModelQueries and RenderDataFactory are shared with the OpenGL
path; the fog switch is in the Vulkan path only (since FIX-H it is read in the shared
`MixinFogRenderer`, through the Vulkan core only).

## Light of translucent faces and faces under ice, PKG-17, 2026-12-18

**Flat translucent faces take the light of the block in front.** `ModelFactory`
set the "own light" metadata bit for every translucent model, so the top of an
ice sheet, honey and slime took the light stored in their own block. Sodium
lights a face that lies on the block side from the block in front of it. The bit
is now set only for a face that lies more than 0.01 inside its block. Faces on a
section border follow the same rule as inner faces, so the sheet shows no
stripe every 32 blocks.

**Faces that look into ice are darkened.** A block whose
`getShadeBrightness` is below 1 and that is not fully opaque (ice, slime)
sets metadata bit 59. Voxy bakes leaves fully opaque, so they do not set it.
`RenderDataFactory` copies the bit of the block in
front into quad bit 63 (`DARKENS_BIT`; the light mask `LM` covers bits 55 to 63,
the light alone bits 55 to 62). The opaque faces that Voxy draws behind leaf
holes take metadata bit 62 of the leaves instead, which every block with a
shade brightness below 1 sets, without the opacity test (since FIX-G, bit 63
becomes part of a shade level, see below). While smooth lighting is on, `ADJACENT_BLOCK_SHADE` is defined as 0.2 (the
vanilla value) and `quad_util.glsl` multiplies such a face by
`mix(shade, 1, indentation)`, but only for models with flag 64. PKG-17 used 0.2
for the shade; since FIX-G it comes from the face's shade level, and since FIX-I
the levels give Sodium's 0.8, 0.4 and 0.2 (see below). Flag 64 now also
covers water, which Sodium lights smoothly; lava and other fluids are lit flat.
A fluid side face is left out: at LOD range the water faces along the edge of
an ice sheet drew a dark outline that loaded chunks do not show. Turning smooth lighting on or off rebuilds the terrain pipelines.

**Limit (fixed in FIX-G).** Sodium averages four samples at each corner; Voxy knew only the
block in front. Inside an ice sheet or a canopy the two agree (0.2). In front
of a single translucent block Sodium gives about 0.8 and Voxy gave 0.2: the floor
under a lone slime block, seen through the slime, was too dark.

**Fluid side faces were not shaded (changed in FIX-G).** Sodium multiplies fluid
faces by 0.8 (north, south) and 0.6 (east, west) in
`DefaultFluidRenderer`. The fluid bake keeps no shade flag, so Voxy draws fluid
sides at full brightness: LOD lava sides read (208, 95, 23) against (149, 93, 61)
loaded. A trial with the Sodium values gave (139, 63, 16), but it also darkened
the water faces at the edge of the frozen sea from luma 57 to 37 in both
lighting modes. The rest of the difference, and the more saturated lava tops,
match haze that loaded chunks add at that distance (PKG-21 keeps clear air).

ModelFactory, RenderDataFactory and the shaders are shared with the OpenGL
path, and `AbstractSectionRenderer` defines `ADJACENT_BLOCK_SHADE` there too,
so the change applies to both paths.

## Shade behind translucent blocks and fluid side faces, FIX-G, 2026-12-18

**A shade level in place of the flag.** Sodium shades each corner of a face by the
mean of four blocks: the block in front, its two neighbours along the face's
edges at that corner, and the block diagonal to it (`AoFaceData`). PKG-17 knew
only the block in front, so the face behind a lone slime or ice block took 0.2
where Sodium gives about 0.8. `RenderDataFactory.withAdjacentShadeLevel` now
counts, for each face that a block in front darkens, which of those neighbours
darken too (`_hasShadeBrightnessBelowOne`, so stone counts as Sodium counts it),
takes the mean of the four corners and rounds it to a level: 1 (shade 0.73),
2 (0.47) or 3 (0.2). FIX-I changed the shades to 0.8, 0.4 and 0.2 (see "Shade
levels, FIX-I"). Bits 63 and 44 of the quad carry the level; bit 44 is
also `SAME_FLUID_ABOVE`, which only side faces of opaque fluids carry, and those
are lit flat, so their quads keep the flag alone. The mesher sets the level
before the greedy merge (`Mesher.putNext`, `ScanMesher2D.cellIndexOfNextPut`), so
faces with different levels are not merged. A neighbour in a section that is not
loaded counts as darkening, as the block in front does. A log of the levels at
the test field showed the slime there is a patch of 6 by 5 blocks (x -200 to
-195, z -79 to -74, y 71), not a lone block: its inner faces stay at level 3,
as in Sodium, and only its border got lighter.

Measured on the M1 Max, render distance 8 against 32, Improved Transparency on,
luma of 40-pixel or smaller block means:

| | accepted base | FIX-G | loaded chunks |
| --- | --- | --- | --- |
| lone slime, side seen from above (4 by 2 pixels) | 91.0 | 96.6 | 116.7 |
| lone ice, side seen from above | 99.6 | 107.4 | 125.4 |
| slime patch side, test field | 79.8 | 80.4 | 109.1 |
| ice sheet top | 141.0 | 141.0 | 158.0 |
| ice sheet top, smooth lighting off | 150.3 | 150.3 | 165.2 |

With smooth lighting off the lone blocks read 99.6 and 111.4, the same in both
jars. The rest of the difference to loaded chunks at the lone blocks and the
slime is Voxy's single texture per outer face (see the honey and slime decision).

**Fluid side faces.** `computeFluidFaceShade` in `quad_util.glsl` gives every
fluid face the dimension's light from above, `NO_SHADE_FACE_TINT` (1 in the
overworld, 0.9 in the Nether), as before FIX-G and as Sodium does
(`DefaultFluidRenderer.updateQuad` lights fluid faces with `Direction.UP` as the
shade face). The side faces of opaque fluids also take Sodium's 0.8 (north,
south) or 0.6 (east, west), so in the Nether a lava side is 0.72 or 0.54; water
sides take no side factor. Three versions were compared in one run with a
temporary switch:

| | no shade | Sodium's rule for every fluid | lava only (kept) | loaded chunks |
| --- | --- | --- | --- | --- |
| lava fall, west face (rgb) | 207.5, 95.0, 23.9 | 138.5, 63.4, 16.5 | 138.6, 63.8, 16.0 | 148.9, 92.7, 60.4 |
| lava fall, north face (rgb) | 207.6, 95.6, 24.4 | 166.1, 76.3, 19.8 | 166.3, 74.8, 17.9 | 170.2, 97.1, 53.1 |
| waterfall, west face (luma) | 74.3 | 54.1 | 73.9 | 86.1 |
| waterfall, north face (luma) | 81.7 | 70.9 | 81.2 | 101.0 |
| water at the ice sheet edge (luma) | 57.1 | 37.4 | 56.9 | 104.4 |

The red of a shaded lava side matches loaded chunks; the green and blue that
loaded chunks have more of come from their haze, which PKG-21 keeps off far
terrain. Shaded water moved away from loaded chunks in every view. The
waterfall is a new test build (below).

**The raised lake.** `chunkBoundClipDepth` places the vanilla water surface
0.013 blocks above the LOD surface. That holds at level 0, and at every level for
the sea, whose top block (y 62) is the second-highest block of its cell. For
other water it holds only at level 0. A cell of level L is 2^L blocks tall, and
the mipper keeps any block that is not air (`Mipper.mip`), so the cell is water
when any block in it is. The LOD draws the surface 1.125 blocks under the top of
the cell (`fluid.glsl`), wherever in the cell Minecraft's surface is. Level 1
draws it 0 or 1 block below Minecraft's surface; there the test point lies at or
below Minecraft's surface, and seen from above that gives at most an overlap,
never a gap. Level 2 draws a lake whose top block is at y 89 one block above
Minecraft's, and one at y 88 two blocks above. Seen from above, the test point
then lies above Minecraft's surface, nearer the camera, and on the rows between
the two points neither Minecraft nor the LOD draws water: a strip of lake floor.

The test lake (top block y 89, x -485 to -435, z 363 to 405) was viewed from the
west across the loaded edge at render distance 12, 16 and 24, pitch 20. With
`voxy.debugWaterTintByLevel=true` (FIX-G review) the LOD water at the edge is
level 0 in all three views, and level 1 starts only near the horizon (default
`sub_division_size` of 64, window 960 pixels high). No strip shows there. A second run
set `sub_division_size` to 256 (the slider's maximum) in `voxy-config.json`. The
lake then meets the loaded edge at level 2, at render distance 24 (camera x
-852) and 32 (camera x -980, y 278.4). Row means of a 40-pixel-wide column
through the lake at the edge, raw 1708 by 960 pictures:

| view | top block | rows of bare floor | floor luma | LOD water luma | Minecraft's water luma |
| --- | --- | --- | --- | --- | --- |
| render distance 24, level 2 | y 89 | 1 | 63.3 | 78.2 | 111.5 |
| render distance 24, level 2 | y 88 | 3 | 127.7 | 95.7 | 130.6 |
| render distance 32, level 2 | y 89 | 1 | 67.5 | 80.2 | 126.2 |
| render distance 32, level 2 | y 88 | 2 | 128.8 | 98.0 | 144.5 |

The rows are floor in both the plain and the level-coloured picture, and water
with `voxy.translucentSkipBound=water`, so the chunk-bound test makes the strip.
Its height is the difference of the two surfaces seen from the camera, about one
pixel per block at 400 to 550 blocks.

FIX-G left the test unchanged; FIX-I changed it (see "The raised lake, FIX-I").
The LOD data holds no height inside a cell, so the test
cannot use Minecraft's real surface. The one rule that never leaves a gap from
above tests at the lowest surface the cell can hold (its bottom plus 8/9 of a
block); from below, at the highest. For the sea, whose surface the 0.013 blocks
already place exactly, that rule would add an overlap of 2^L - 2 blocks at
level L of 2 or more seen from above, and of 1 block at every level from 1 seen
from below: the band along the loaded edge that FIX-D removed. Both the strip and
that band need level 2 or more at the loaded edge, which the default settings
did not reach on this Mac.

In the level-2 pictures, three rows just inside the near wall of the lake also
show the LOD water under Minecraft's water (rows 486 to 488 at render distance
24). Level 0 shows no such rows there. Its cause was not looked for.

**Under the ice.** FIX-B scenes h and i match loaded chunks and the FIX-B
pictures with Improved Transparency on and off: the upper and horizon block
means stay within 1.6 luma of the loaded pictures; kelp and fish move between
pictures. The FIX-G review run repeated them with the Nether factor in
`computeFluidFaceShade` (1 in the overworld, so no change is expected): over
the top fifth and a band at the horizon, every LOD mean stays within 1.0 luma
of the loaded picture of the same run and within 0.8 luma of the FIX-G run.

`RenderDataFactory`, `ScanMesher2D`, `quad_format.glsl` and `quad_util.glsl`
are shared with the OpenGL path, which also defines `ADJACENT_BLOCK_SHADE`
(`AbstractSectionRenderer`), so both paths take the levels and the lava shade.

## The haze across the loaded edge, FIX-H, 2026-12-18

**What was wrong.** PKG-21 stretched Minecraft's clear-air fog to Voxy's distance for the LOD
only. Loaded chunks kept Minecraft's own clear-air fog, which in the overworld starts at 0 and
ends at 1024 blocks whatever the render distance. At render distance 8, with Voxy's default 16
sections (8192 blocks), loaded terrain at its edge (128 blocks) had 12.5% fog and the LOD right
behind it 0.2%, so the haze stopped at the loaded edge.

**Which fog fields reach what** (Minecraft 26.4 and Sodium 0.9.4, read from the shaders in their
jars and with javap). `FogRenderer.setupFog` returns one `FogData` a frame. Minecraft keeps it in
the camera render state and uploads it into the fog buffer; Sodium copies it into its chunk fog
(`FogRendererMixin`) when `setupFog` returns, after Voxy's mixin.

| reader | fields |
| --- | --- |
| loaded chunks (Sodium `block_layer_opaque.fsh`, also for translucent terrain) | colour, environmental start and end (spherical distance), render-distance start and end (cylindrical distance) |
| entities, particles, block entities, lines (`entity.fsh`, `particle.fsh`, `block.fsh`, `position.fsh`) | the same four distances and the colour |
| sky (`sky.fsh`) | colour and the sky end only (the smaller of the render distance and 512 blocks in the overworld) |
| clouds (`clouds.fsh`) | the cloud end only |
| Voxy's composite (Vulkan) | colour, environmental start and end, from the camera render state |

Minecraft takes the first fog environment that applies, in this order: lava, powder snow,
blindness, darkness, water, clear air (`AtmosphericFogEnvironment`, fog type `ATMOSPHERIC`; a
camera in no fluid has type `NONE`, which `FogRenderer.getFogType` turns into `ATMOSPHERIC`).
Rain moves the clear-air start to -160 and the end to 768 blocks. A boss fight that makes world
fog sets the start to 10 at most and the end, sky end and cloud end to 96 at most.

**The change.** `MixinFogRenderer` asks the same environment list in the same order. When
Minecraft chose clear air, the fog mode draws fog, and the fog is not thick (it ends beyond
`VkCompositor.fogCapBaseDistance()`), `VkRenderCore.stretchClearAirFog` multiplies the
environmental start and end by Voxy's distance divided by Minecraft's, once, in the `FogData`
itself. Loaded chunks, entities, particles and the LOD then share one fog curve, and the haze
runs on across the loaded edge. The composite no longer stretches the distances; it stretches only
its cap distance, so the cap value is the same as before. The sky end and cloud end are left
alone, so the sky and the LOD edge meet as before. Water, lava, powder snow, blindness, darkness
and thick fog stay exactly as Minecraft set them and still hide the LOD. The change makes loaded
chunks much clearer: at render distance 8 the loaded edge now has 0.2% fog, at 32 (stretch 16)
3%; the LOD edge keeps the fog Minecraft gives the edge of its own render distance.

**Fog modes.** `FOG_AND_FADE` (default) and `FOG`: the stretched clear-air fog on loaded chunks
and the LOD; `FOG_AND_FADE` also fades the far LOD edge into the sky. `FADE` and `OFF`: as
before, Minecraft's environmental fog is pushed out of reach (unless it ends within 10 blocks),
the composite draws no fog and nothing is stretched; `FADE` keeps the edge fade. In every mode
the render-distance fog stays pushed out, as before.

**OpenGL.** The mixin is shared, but it stretches only when the Vulkan core runs
(`VoxyRenderSystem.vkCore`). The OpenGL path never stretched: there loaded chunks and the LOD
both keep Minecraft's own fog, so it had no step. Its code is unchanged and compiles.

**Measured** 2026-12-18 on the M1 Max, Improved Transparency on, one run with the FINAL jar and
one with the FIX-H jar, the same poses. Steps, pictures and the row tool are in the FIX-H notes
folder. Two views look straight east along the loaded edge, so it is a row of the picture:
the sea at (-249.5, 100, -470.5) and land at (-150, 120, -300.5). Luma is the mean over the
middle columns; "step" is (LOD minus the render distance 32 picture) beyond the edge minus the
same in front of it, so terrain differences cancel.

| view | before FIX-H | after FIX-H |
| --- | --- | --- |
| sea, render distance 8, the two rows across the water edge (row 486 to 488) | 65.9 to 70.2 (+4.3) | 65.8 to 65.2 (-0.6; the 32 picture: -0.4) |
| sea, render distance 8, step | 23.0 | 0.8 |
| sea, render distance 16, step | 40.4 | 2.2 |
| land, render distance 8, step | 35.0 | 0.5 |
| land, render distance 16, step | 26.7 | 1.5 |
| sea in rain, render distance 8, rows 486 to 488 | +1.3 | -0.3 |
| sea at night, render distance 8, rows 486 to 488 | +1.8 | -0.2 |

On land the edge follows the terrain, so it spreads over about 40 rows and only the step is
given. The FINAL far views (a, b, c, j, the FIX-D band poses, v1) now read within 1.5 luma of the
render distance 32 pictures in each 240-row band of the lower half of the frame, against up to 37
before (glass floors). One band differs by 3.1: the a8 pose looks up, so rows 480 to 719 hold the
horizon, where the sky of render distance 8 is lighter than that of 32 (Minecraft's sky end is the
smaller of the render distance and 512 blocks); the LOD there reads the same as in the final
test. The render distance 32 pictures themselves lost most of their haze (frozen sea, rows 480 to
719: 98.8 to 70.3). Powder snow, blindness and darkness pictures are the same, pixel for pixel, as in the
final test; underwater and lava differ only where water plants and lava move.

Older far comparisons in this file (FIX-F, PKG-17, FIX-G) were made with the loaded-chunk haze
of Minecraft's own fog, so their "haze that loaded chunks add" no longer applies.

## The raised lake, shade levels and the cutout mip level, FIX-I, 2026-12-18

**The raised lake, FIX-I.** `vanillaSurfaceForChunkBound` in `quads3.vert` now picks the
height of Minecraft's surface that the chunk-bound test of a fluid top face uses:

- A cell that holds the sea's surface block (`SEA_SURFACE_BLOCK_Y`, the level's
  `getSeaLevel() - 1`, a define of the translucent vertex modules) keeps the rule of FIX-D:
  the surface 0.013 blocks above the LOD surface. The sea's top block is the second-highest
  block of its cell at every level, so that height is exact and the FIX-D band does not come
  back.
- Any other cell takes the lowest surface the cell can hold when the camera is above the LOD
  surface (the bottom of the cell plus 8/9 of a block, less 0.001), and the highest when the
  camera is below it (the bottom of the top block plus the same). At level 0 the three heights
  are the same.

The test point then never lies on the side of Minecraft's surface that drops LOD water where
Minecraft has none, so no strip of lake floor shows. Where Minecraft's surface lies higher in
the cell, both draw the water on those rows: up to 2^L - 1 blocks of overlap at level L. The new
heights always lie at or behind the old one, seen from the camera, so the test drops no
fragment that it kept before.

Measured on the M1 Max with the FIX-G test lake (top block y 89, then y 88) and
`sub_division_size` 256, so the lake meets the loaded edge at level 2. The old rule was kept
behind a temporary switch for the run. Row means of a 40-pixel-wide column through the lake at
the edge (x 835 to 874), raw 1708 by 960 pictures; 127.7 and 128.8 are bare floor:

| view | rule | row 482 | row 483 | row 484 |
| --- | --- | --- | --- | --- |
| render distance 24, top y 89 | FIX-G | 127.7 | 95.4 | 95.3 |
| | FIX-I | 95.8 | 95.6 | 95.8 |
| | bound skipped for water | 95.3 | 95.2 | 95.4 |
| render distance 24, top y 88 | FIX-G | 127.7 | 127.7 | 127.8 |
| | FIX-I | 96.0 | 96.1 | 96.1 |
| | bound skipped for water | 95.0 | 95.0 | 95.1 |
| render distance 32, top y 89 | FIX-G | 128.8 | 96.4 | 96.4 |
| | FIX-I | 98.3 | 98.5 | 96.4 |
| render distance 32, top y 88 | FIX-G | 128.8 | 128.8 | 96.4 |
| | FIX-I | 99.0 | 98.9 | 97.0 |

The final build, without the switch, gave the same rows: 94.7 to 99.0 on rows 480 to 485 in all four
views, and no row of bare floor.

No far water is lost. With `voxy.debugWaterTint` and `voxy.debugWaterTintByLevel` on, every
LOD water pixel of the old rule is also a LOD water pixel of the new rule, in every view of both
runs: the four strip views above, the strip views at render distance 12, 16 and 24 with the
default `sub_division_size` of 64, and the sea views r3-high, r3-low, a8 pose and j (render
distance 8) and a8 from 200 blocks up (render distance 16), at both sizes. The new rule adds
LOD water only on the strip rows (68 to 70 pixels a row at render distance 24, 52 to 53 at 32).
In the sea views and the default-size strip views the two rules give the same pixels. The
FIX-D band region at r3-high (x 820 to 879, y 575 to 614) read 61.7 (old) and 61.2 (new) at
size 64, 60.3 and 61.3 at size 256, against 73.8 and 73.9 with `voxy.translucentSkipBound=water`.

Limits: water below the sea's surface block inside a cell that holds that block (a pond a few
blocks under sea level on land) still takes the sea's height, so at level 2 or more it can show
a strip. Whether the sea meets the loaded edge at level 2 in these views was not checked
pixel by pixel; the sea views at size 256 had level 2 water, and its pixels did not change.

**Lake tops y 90 and y 91 (FIX-I review).** Tops 88 and 89 are the two heights where the new
rule adds the least overlap. Cell y 88 to 91 is one level 2 cell, so a second run (same views,
same column, `sub_division_size` 256) raised the walls to y 91 and filled the lake to y 91, then
lowered it to y 90. A temporary switch gave three rules: the old one, FIX-I's, and a middle one
that tests from above at the bottom of the cell plus one block (y 89.888 at level 2). Rows where
both draw the water, and their luma:

| view | old | FIX-I | middle | LOD water beyond | Minecraft's water in front | loaded chunks (rd32) |
| --- | --- | --- | --- | --- | --- | --- |
| top 91, render distance 24 | 1 row, 84.7 | 4 rows, 84.2 | 2 rows, 84.5 | 91 to 93 | 78 to 80 | 80.1 |
| top 91, render distance 32 | 1 row, 86.1 | 3 rows, 85.8 to 86.6 | 2 rows, 87.0 to 87.2 | 93 to 96 | 79 to 83 | |
| top 90, render distance 24 | none | 3 rows, 85.4 to 85.5 | 1 row, 85.1 | 94 to 97 | 79 to 81 | 82.1 |
| top 90, render distance 32 | none | 2 rows, 87.8 | 1 row, 88.3 | 96 to 99 | 80 to 83 | |

One block of height makes about 1.3 rows at render distance 24 and 1 row at 32, which matches the
camera heights and distances.
A second picture of FIX-I's rule a few frames later differs by 0.9 luma or less on these rows.
With all four tops, the rules leave:

| top | old | FIX-I | middle |
| --- | --- | --- | --- |
| 88 | 2 blocks of bare floor | exact | 1 block of bare floor |
| 89 | 1 block of bare floor | 1 block of overlap | exact |
| 90 | exact | 2 blocks of overlap | 1 block of overlap |
| 91 | 1 block of overlap | 3 blocks of overlap | 2 blocks of overlap |

The rows where both draw read darker than the LOD water around them, not lighter: 84 to 88
luma, between the LOD water beyond the edge and Minecraft's water in front of it, and nearer
than the LOD water to the loaded chunks of the same view. In zoomed crops they show as a thin
dark line across the lake; at full size they are faint. A row of bare floor reads 30 luma or
more above the water around it (127.7 and 128.8 against 95 to 99, tables above). So FIX-I's rule
stays: it never shows the floor, and its worst case here is 4 rows of this darker water. The
middle rule cuts the worst overlap from 3 blocks to 2 but shows a row of floor at top 88. The choice between a
thin floor strip and a thin line of water drawn twice is Derek's to make; until then the code
takes the line of water.

Not measured: levels 3 and 4 at the loaded edge, where the overlap can reach 7 and 15 blocks.
These views give level 2 at the edge with the largest `sub_division_size` (256) and render
distance (32). At render distance 24, with tops 89 to 91, the LOD water beyond the edge reads 11
to 15 luma above the loaded chunks of the same place; that difference does not come from this
test (cause not checked).
Pictures, zoomed crops and the row table: `FIX-I/r2/` in the review notes.

**Shade levels, FIX-I.** `computeAdjacentBlockShade` in `quad_util.glsl` turns the three levels
into Sodium's mean shade for the case each stands for: `mix(1, ADJACENT_BLOCK_SHADE, w)` with
`w` 0.25, 0.75 and 1, so 0.8 behind a lone block (4 of Sodium's 16 corner samples darken),
0.4 behind the edge of a sheet (12 of 16) and 0.2 behind its inside (16 of 16). FIX-G gave
0.733, 0.467 and 0.2. `RenderDataFactory.withAdjacentShadeLevel` keeps its levels: 4 to 7
darkening samples give level 1, 8 to 13 level 2, 14 to 16 level 3, the nearest of the three
cases (8, a row one block wide, and 14 lie halfway and take the darker level). Measured in one
run with a temporary switch, render distance 8 against 32, Improved Transparency on, luma:

| | FIX-G levels | FIX-I levels | loaded chunks | smooth lighting off |
| --- | --- | --- | --- | --- |
| lone slime, side seen from above (FIX-G region, 4 by 2 pixels) | 97.7 | 98.5 | 96.6 | 100.4 |
| lone ice, side seen from above | 108.9 | 109.8 | 107.2 | 112.8 |
| ice sheet, inside (100 by 25 pixels) | 141.0 | 141.0 | 141.5 | 150.4 |
| ice sheet, far edge rows (90 by 2 pixels) | 143.4 | 142.6 | 140.8 | 149.6 |
| slime patch side, test field | 80.4 | 80.2 | 81.0 | |

The lone blocks get lighter, as Sodium's mean says, and move 0.8 to 0.9 luma away from loaded
chunks: since FIX-H the loaded side reads 96.6 where FIX-G measured 116.7 under the old fog, and
the LOD was already lighter than it. The edge of the ice sheet moves 0.8 toward loaded chunks;
the inside does not change. The rest of the difference at the lone blocks is Voxy's single
texture per outer face (see the honey and slime decision).

**Cutout mip level, FIX-I: not changed.** FIX-E's alpha test reads the mip level the hardware
picks for the colour, from the larger of the two derivatives. Iron bars and short grass read
0.94 and 0.96 of loaded chunks at the far view v1 with equal fog. Three other levels were tried
in one run with a temporary switch, each read by `textureLod` for the alpha alone:

- `max2`: the same level, capped at 2.
- Sodium's level: the log of the geometric mean of the two derivative lengths in texels, as
  `sampleRGSS` in Sodium's `block_layer_opaque.fsh` picks it (Sodium 0.9.4; options.txt has
  `textureFiltering:1`, which is RGSS).
- Sodium's level with its four rotated-grid samples averaged, blended to the plain sample where
  a texel covers less than 2 pixels, as `sampleRGSS` does.

Luma as a share of loaded chunks of the same run, FIX-F regions (`regions-v1.txt`), v1 with
`voxy.debugFogUnstretched=true` on both pictures:

| model | now | max2 | Sodium's level | with 4 samples |
| --- | --- | --- | --- | --- |
| iron bars | 0.94 | 0.98 | 0.94 | 0.94 |
| short grass | 0.96 | 1.00 | 0.96 | 0.96 |
| rail | 0.98 | 0.94 | 0.98 | 0.98 |
| fence | 1.07 | 0.99 | 1.07 | 0.99 |
| kelp | 0.99 | 0.97 | 0.99 | 0.99 |
| bar wall (ebars) | 0.98 | 1.01 | 0.98 | 1.00 |

Only `max2` lifts the bars and the grass, and it moves other models away from loaded chunks:
rail to 0.94 at v1, cobweb from 0.96 to 0.89 and fence from 0.85 to 0.83 at the steep view v2
(whole-box regions from the FIX-E boxes), the bar grid seen from above from 0.97 to 0.96. It
also makes the bars shimmer: over four pictures a few frames apart and moved 0.05 and 0.15
blocks sideways, the bars' luma spread 4.0 (now 0.6) and the fence's 5.1 (now 2.1); in the
pictures the bar grid turns into vertical lines. So the alpha test is unchanged. Sodium's
level gives the same ratios as now within 0.01 at the far views, so the gap to loaded chunks does not come
from the choice of level. With the four samples the fence comes to 0.99 to 1.01 far and the
near air-grid bars from 0.91 to 0.98, but the far bars and grass do not move, the fence
shimmers more (6.1) and a few near models move away (ladder at the platform 0.89 to 0.87);
it is not part of this change. Tables: `FIX-I/table-cutout-experiment.txt` and
`table-cutout-v1-tight-experiment.txt` in the review notes.

**Fluid quad counter.** In the default five-pass order the fluid depth pass and the nearest
water pass draw the same water quads, and both counted them on `VOXY_DEBUG_FLUID_QUAD_COUNT`.
The fluid depth pass now takes a vertex module built without the counter
(`buildBehindWaterPipelines`).

**OpenGL.** `fluid.glsl`, `quad_util.glsl` and `RenderDataFactory` are shared with the OpenGL
path, so it takes the new shade levels too. `vanillaSurfaceForChunkBound` sits under
`VOXY_VULKAN && TRANSLUCENT`, so the OpenGL path neither has it nor needs `SEA_SURFACE_BLOCK_Y`.
The OpenGL variants of the shared shaders (opaque and translucent terrain, the cull boxes, the
traversal), assembled as `ShaderLoader` and `Shader.Builder` do, compile and link with
glslangValidator 16.7.0 under OpenGL rules: with and without smooth lighting, overworld and
Nether light, both depth ranges and directions, with the ivec2 quad format of a driver without
`GL_ARB_gpu_shader_int64`, and with stand-ins for the Iris pipeline's `PATCHED_SHADER` and TAA
functions, which this fork does not build. The OpenGL path itself cannot run on this Mac.

## Branches

`port/26.4` is the only water branch. `port/26.4-eau-base` is tagged
`archive/26.4-eau-base`: its 14 commits are the first water attempts, and
`port/26.4` already carries them in another form (the fluid mesher, the bakery
null-check, the translucent target). Nothing is merged from it.

## Switches

All read once at startup, unless the row says otherwise.

| switch | default | what it does |
| --- | --- | --- |
| `voxy.waterVanilla` | `true` | sprite colour and sprite alpha only. `false` brings the synthetic ramp back |
| `voxy.waterInOpaque` | `false` | `true` adds the plain opaque water command back, which draws the water opaque |
| `voxy.waterOnce` | `true` | `false` drops the stencil one-blend-per-pixel test of the fluid pass, and the grid of tiles comes back. The other translucent quads blend on every layer with either value. Since PKG-16 the fluid pass writes no depth, so with `false` every water layer in front of opaque terrain blends, also one behind another water layer (not measured). Since FIX-B, with `voxy.translucentBehindWater=true`, `false` lets only the water faces at the nearest water depth (within the depth bias of that pass) blend more than once, such as the overlap band of the sheet; a water layer behind another does not blend |
| `voxy.waterDepthEqual` | `false` | `true` uses the equal depth compare instead of the strict one. Since FIX-D it also draws the PKG-16 order, as `voxy.debugNoDepthTest` and `voxy.debugWaterNoCull` do: with any of the three, the pass behind the water and the pass in front of it could both blend a non-fluid face at the water depth |
| `voxy.translucentSkipBound` | `none` | `water` makes the fluid quads skip the chunk-bound test again, `all` every translucent quad (the rule before FIX-D). Read every frame; a new value rebuilds the terrain pipelines. Measured 2026-12-18 on the M1 Max, render distance 8, Improved Transparency on, at the r3-high view: the band read (52.4, 86.8, 152.9) with `all` and `water`, (46.1, 73.7, 122.0) with `none`, against (48.4, 76.5, 128.3) for the loaded water below it. With Improved Transparency off, above the water (r3-high, the frozen sea, the glass wall, the glass floors, the lava, the test field, the platform), no 40-pixel block mean changed by more than 3; under water the changes stayed on moving plants, ripples and fish, as between two pictures taken with the same value |
| `voxy.translucentDepthPass` | `true` | `false` leaves out the depth-only pass, and both colour passes write depth as they blend. Read every frame, not at startup. Measured 2026-12-17 on the M1 Max, same camera, switched in game: with `false` the red pane grid of the test field loses layers where its crossing faces meet; water, ice, the glass wall and the glass floors do not change; the frame rate does not change (207.1 fps either way with vsync off), so the frame is limited by something other than this pass |
| `voxy.translucentBehindWater` | `true` | `false` brings back the PKG-16 order (fluid pass, other translucent pass, depth pass), so glass and ice behind water blend over it again. Read every frame. `voxy.debugNoDepthTest`, `voxy.debugWaterNoCull` and `voxy.waterDepthEqual` also draw that order. Not used when `voxy.translucentDepthPass=false`. Measured 2026-12-17 on the M1 Max with `voxy.gpuTimer=true` and vsync off, at three fixed views, switched in game every 20 seconds, about 7,000 frames for each order and view: the translucent passes took 0.437 ms (`false`) and 0.632 ms (`true`) over the frozen sea, 0.480 and 0.688 ms over the test field, and 0.222 and 0.374 ms under water. The whole Voxy frame took 0.03 to 0.17 ms more (1 to 5 percent), less than the spread of its 240-frame means. The frame rate stayed at about 120 fps in both orders; vsync off did not lift that limit on this Mac (cause not checked) |
| `voxy.waterDepthBias`, `voxy.waterDepthBiasSlope` | `16`, `1` | the depth bias of the nearest water pass, in last-bit steps and in pixels of slope; `0` turns a part off. Read once at startup. Measured 2026-12-17 at the test field platform, render distance 2: with `0`, `0` the shading of the water under the platform differed between `voxy.translucentBehindWater` `true` and `false`; with `16`, `0` it still differed; with `16`, `1` it matched. The same bias on the water depth pass instead opened gaps in the water along the shores |
| `voxy.gpuTimer` | `false` | `true` writes GPU timestamps at the start and end of the Voxy frame and around the translucent passes, reads them once the frame has retired, and logs the mean every 240 frames for each translucent order. The numbers in the `voxy.translucentBehindWater` row come from it. It changes no picture; its own cost (4 timestamps and 1 query reset a frame) was not measured |
| `voxy.debug` | `false` | `/voxyresize` and `/voxyleave`, for a headless session |
| `voxy.debugFogUnstretched` | `false` | `true` turns off the PKG-21 stretch of the clear-air fog, so the LOD gets Minecraft's own fog; since FIX-H loaded chunks, entities and particles get it too, as they did before FIX-H. Read every frame. For comparing far LOD pictures with loaded chunks at equal fog. Measured 2026-12-18 on the M1 Max at the FIX-E far view (v1, render distance 8 against 32): stone went from 0.93 to 0.99 of loaded chunks, iron bars from 0.72 to 0.94, leaves from 0.55 to 0.97 |
| `voxy.debugFluid` | `false` | the bake and mesh lines for a report |
| `voxy.debugWaterTintByLevel` | `false` | with `voxy.debugWaterTint=true`, paints each fluid quad by its LOD level in place of magenta: level 0 magenta, 1 yellow, 2 cyan, 3 or more red. Read when the terrain pipelines are built (a new `voxy.translucentSkipBound` value rebuilds them). Added in the FIX-G review to say which level meets the loaded edge (see "The raised lake") |
| `voxy.debugBlockQuads` | unset | `minX,minZ,maxX,maxZ` in blocks: for each section mesh that overlaps the box, logs the quads per bucket and per block ("Voxy block quads", at most 4000 lines). It changes no picture. Used in FIX-E to count the pane and bar quads that the PKG-18 rule adds |

A switch is added only with a row in this table and a measurement that says what
it changed.
