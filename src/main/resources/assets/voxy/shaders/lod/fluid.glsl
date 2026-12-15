//How far a fluid quad (water, lava, a fluid of another mod) grows past its cells, in
//cell units. Three places need it, so it lives here: lod/quad_util.glsl grows the
//geometry and offsets the UV by it, and the two culling tests grow their boxes by at
//least as much, so that no fluid is drawn outside a tested box:
//lod/hierarchical/screenspace.glsl for a node, lod/gl46/cull/raster.vert for a section.
//
//The water sheet is not broken by a height step: the dark dashes were small holes
//inside the sheet, two cells wide at a level boundary. Measured with
//tools/voxywater.py (fixed cameras, settled LOD), dark pixels in the far water:
//0.25 -> 109 at eye level and 80 from above, 0.5 -> 86 and 5, 1.0 -> 41 and 2,
//2.0 -> 2 and 0.
#define FLUID_EDGE_EPSILON 2.0

//How far the water surface sits below the top of the LOD cell that holds it.
//Vanilla water tops out 1/8 of a block under its own block top. The cell that
//holds the surface is 2^lodScale blocks tall, so its top is the next multiple of
//lodScale above the surface. At the nearest level that top is the block's own top,
//so the drop is 1/8. Above it the sea's cell top is 64 and the surface 62.875, so
//the drop is 1 + 1/8. Both numbers are in blocks, never scaled by lodScale.
#define FLUID_SURFACE_DROP_NEAR 0.125
#define FLUID_SURFACE_DROP_FAR 1.125
