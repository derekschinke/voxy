package me.cortex.voxy.client.core.rendering.building;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import me.cortex.voxy.client.core.backend.VoxyGraphicsBackend;
import me.cortex.voxy.client.core.model.IdNotYetComputedException;
import me.cortex.voxy.client.core.model.ModelFactory;
import me.cortex.voxy.client.core.model.ModelQueries;
import me.cortex.voxy.client.core.rendering.util.SharedIndexBuffer;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.client.core.util.ScanMesher2D;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.util.UnsafeUtil;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.commonImpl.VoxyCommon;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.Fluids;
import org.lwjgl.system.MemoryUtil;

import java.util.Arrays;


public class RenderDataFactory {
    private static final boolean BUILD_OCCUPANCY_SET = false;

    private static final boolean CHECK_NEIGHBOR_FACE_OCCLUSION = true;
    private static final boolean DISABLE_CULL_SAME_OCCLUDES = false;//TODO: FIX TRANSLUCENTS (e.g. stained glass) breaking on chunk boarders with this set to false (it might be something else????)

    private static final boolean VERIFY_MESHING = VoxyCommon.isVerificationFlagOn("verifyMeshing");
    //-Dvoxy.debugFluidMarker=true marks every quad the fluid mesher emits, so the
    //shader can paint it green without any pass tint being on.
    //-Dvoxy.debugWaterOnly=true is the same switch under the name the docs give: it
    //paints every quad the fluid mesher emitted and nothing else, in every pass.
    private static final boolean FLUID_MARKER = Boolean.getBoolean("voxy.debugFluidMarker")
            || Boolean.getBoolean("voxy.debugWaterOnly");

    //TODO: MAKE a render cache that caches each WorldSection directional face generation, cause then can just pull that directly
    // instead of needing to regen the entire thing

    //Ok so the idea for fluid rendering is to make it use a seperate mesher and use a different code path for it
    // since fluid states are explicitly overlays over the base block
    // can do funny stuff like double rendering


    private final WorldEngine world;
    private final ModelFactory modelMan;
    private final WaterBiomeBlend waterBlend;

    //private final long[] sectionData = new long[32*32*32*2];
    private final long[] sectionData = new long[32*32*32*2];
    private final long[] neighboringFaces = new long[32*32*6];
    //private final int[] neighboringOpaqueMasks = new int[32*6];

    private final int[] opaqueMasks = new int[32*32];
    private final int[] nonOpaqueMasks = new int[32*32];
    private final int[] fluidMasks = new int[32*32];//Used to separately mesh fluids, allowing for fluid + blockstate
    private final int[] holeMasks = new int[32*32];//Blocks drawn opaque that loaded chunks show with holes, see generateOpaqueFacesBehindHoles
    //Which blocks of the bottom layer of the section above hold a fluid, one mask over x per z (see fluidMaskAbove)
    private final int[] fluidMasksOfSectionAbove = new int[32];
    private boolean fluidMasksOfSectionAboveRead;


    //TODO: emit directly to memory buffer instead of long arrays

    //Each axis gets a max quad count of 2^16 (65536 quads) since that is the max the basic geometry manager can handle
    private final MemoryBuffer quadBuffer = new MemoryBuffer(8*(8*(1<<16)));//6 faces + dual direction + translucents
    private final long quadBufferPtr = this.quadBuffer.address;
    private static final boolean DEBUG_QUAD_CORNERS = Boolean.getBoolean("voxy.debugQuadCorners");
    private static final java.util.concurrent.atomic.AtomicInteger[] DEBUG_CORNER_SLOTS = {
            new java.util.concurrent.atomic.AtomicInteger(), new java.util.concurrent.atomic.AtomicInteger()};
    private static final boolean DEBUG_QUAD_COUNTS = Boolean.getBoolean("voxy.debugQuadCounts");
    private static final java.util.concurrent.atomic.AtomicInteger DEBUG_QUAD_LINES =
            new java.util.concurrent.atomic.AtomicInteger();
    private final int[] quadCounters = new int[8];
    //-Dvoxy.debugBlockQuads=minX,minZ,maxX,maxZ (block coordinates): each section built that overlaps this box logs the
    // quads of each bucket and of each kind of block, to count the faces kept between panes and bars (PKG-18)
    private static final int[] DEBUG_BLOCK_QUADS_BOX = parseDebugBox(System.getProperty("voxy.debugBlockQuads"));
    private static final int DEBUG_BLOCK_QUADS_LINE_LIMIT = 4000;
    private static final java.util.concurrent.atomic.AtomicInteger DEBUG_BLOCK_QUADS_LINES =
            new java.util.concurrent.atomic.AtomicInteger();
    //Quads of the section being built, by model id. Only kept while -Dvoxy.debugBlockQuads is set
    private final it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap quadsPerModel =
            DEBUG_BLOCK_QUADS_BOX == null ? null : new it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap();


    private int minX;
    private int minY;
    private int minZ;
    private int maxX;
    private int maxY;
    private int maxZ;

    //Local boxes of the water quads and of the ground quads of the section being built.
    private int fMinX, fMinY, fMinZ, fMaxX, fMaxY, fMaxZ;
    private int oMinX, oMinY, oMinZ, oMaxX, oMaxY, oMaxZ;
    private static final java.util.concurrent.atomic.AtomicInteger BOX_LOGS = new java.util.concurrent.atomic.AtomicInteger();

    private int quadCount = 0;
    //The raw cells of the section being meshed, set by prepareSectionData.
    private long[] rawSectionData;

    //LOD level of the section being meshed, and how many fluid quads it emitted
    //(both only feed the -Dvoxy.debugFluidStats counter).
    private int currentLvl;
    private int fluidQuadsThisSection;
    private boolean shadeCorners;
    private final LongArrayList cornerSkyRecords = new LongArrayList();

    private final OccupancySet occupancy;

    //Wont work for double sided quads
    private final class Mesher extends ScanMesher2D {
        public int auxiliaryPosition = 0;
        public boolean doAuxiliaryFaceOffset = true;
        public int axis = 0;//Y,Z,X
        //Set while the fluid generators run, so emitQuad knows the quad is water.
        public boolean fluidQuad;

        //A face the block in front darkens gets its shade level here, before the greedy merge, so faces with different
        // levels stay apart. The cell index and the mesher's layer give the block that owns the face, as emitQuad
        // places it
        @Override
        public void putNext(long data) {
            boolean blend = this.fluidQuad && waterBlend != null && (data & 6) == 0;
            // A leaf facing air can still have shaded corners along a branch.
            boolean cornerLighting = false;
            if (shadeCorners && !this.fluidQuad && data != 0) {
                long model = modelMan.getModelMetadataFromClientId((int) (data >>> 26) & 0xFFFF);
                cornerLighting = ModelQueries.isCutoutLeaf(model) || ModelQueries.isFullyOpaque(model);
            }
            if (blend || cornerLighting || (data&DARKENS_BIT) != 0) {
                int side = (int) (data&1);
                int ownerLayer = this.auxiliaryPosition + 1 - (this.doAuxiliaryFaceOffset?side:1);
                int cell = this.cellIndexOfNextPut();
                if (cornerLighting || (data&DARKENS_BIT) != 0) {
                    data = RenderDataFactory.this.withAdjacentShadeLevel(data, this.axis, ownerLayer, cell, cornerLighting);
                }
                if (blend) data = waterBlend.blend(data, this.axis, ownerLayer, cell);
            }
            super.putNext(data);
        }

        //Note x, z are in top right
        @Override
        protected void emitQuad(int x, int z, int length, int width, long data) {
            if (VERIFY_MESHING) {
                if (length<1||length>16) {
                    throw new IllegalStateException("length out of bounds: " + length);
                }
                if (width<1||width>16) {
                    throw new IllegalStateException("width out of bounds: " + width);
                }
                if (x<0||x>31) {
                    throw new IllegalStateException("x out of bounds: " + x);
                }
                if (z<0||z>31) {
                    throw new IllegalStateException("z out of bounds: " + z);
                }
                if (x-(length-1)<0 || z-(width-1)<0) {
                    throw new IllegalStateException("dim out of bounds: " + (x-(length-1))+", " + (z-(width-1)));
                }
            }

            RenderDataFactory.this.quadCount++;

            x -= length-1;
            z -= width-1;

            if (this.axis == 2) {
                //Need to swizzle the data if on x axis
                int tmp = x;
                x = z;
                z = tmp;

                tmp = length;
                length = width;
                width = tmp;
            }

            //Lower 26 bits can be auxiliary data since that is where quad position information goes;
            int auxData = (int) (data&((1<<26)-1));
            data &= ~((1L<<26)-1);

            int axisSide = auxData&1;
            int type = (auxData>>1)&3;//Translucent, double side, directional

            if (VERIFY_MESHING) {
                if (type == 3) {
                    throw new IllegalStateException();
                }
            }

            //Shift up if is negative axis
            int auxPos = this.auxiliaryPosition;
            auxPos += 1-(this.doAuxiliaryFaceOffset?axisSide:1);//Shift

            if (VERIFY_MESHING) {
                if (auxPos > 31) {
                    throw new IllegalStateException("OOB face: " + auxPos + ", " + axisSide);
                }
            }

            final int axis = this.axis;
            int face = (axis<<1)|axisSide;

            int encodedPosition = face;
            if (type != 0 && (data & CORNER_COUNTS) != 0) {
                if (length != 1 || width != 1) {
                    throw new IllegalStateException("A face with varying corner shading must cover one block");
                }
                int counts = (data & SKY_RECORD_MASK) == SKY_RECORD_MASK
                        ? (int) cornerSkyRecords.getLong(auxData >>> 3) : auxData;
                encodedPosition |= counts & (0xFF << 3);
            } else {
                encodedPosition |= ((width - 1) << 7) | ((length - 1) << 3);
            }
            encodedPosition |= x << (axis==2?16:21);
            encodedPosition |= z << (axis==1?16:11);
            int shiftAmount = axis==0?16:(axis==1?11:21);
            //shiftAmount += ;
            encodedPosition |= auxPos << (shiftAmount);

            long quad = data | Integer.toUnsignedLong(encodedPosition);
            if (RenderDataFactory.this.quadsPerModel != null) {
                RenderDataFactory.this.quadsPerModel.addTo((int) ((quad>>>26)&0xFFFF), 1);
            }

            //-Dvoxy.debugQuadCorners=true: one water quad from a far level and one from a
            //near level, with the cell span its four corners cover.
            if (DEBUG_QUAD_CORNERS && this.fluidQuad) {
                int slot = RenderDataFactory.this.currentLvl >= 3 ? 0 : 1;
                if (DEBUG_CORNER_SLOTS[slot].getAndIncrement() == 0) {
                    Logger.info("Voxy waterquad: lvl=" + RenderDataFactory.this.currentLvl
                            + " axis=" + axis + " x=" + x + " z=" + z
                            + " length=" + length + " width=" + width + " auxPos=" + auxPos
                            + " spanX=" + (length - 1) + " spanZ=" + (width - 1));
                }
            }

            if (this.fluidQuad) {
                //Bit 45 carries the emission-time fluid marker to the shader (see
                //quad_format.glsl). Bits 42 and 43 belong to the inward copies of fluid
                //faces (IS_INWARD_COPY, NEEDS_INWARD_COPY), bit 44 marks a side face
                //of an opaque fluid with the same fluid above (SAME_FLUID_ABOVE), and
                //63 with 44 holds the shade level of a face darkened by the block in
                //front of it (withAdjacentShadeLevel).
                if (FLUID_MARKER) {
                    quad |= 1L<<45;
                }
                RenderDataFactory.this.fluidQuadsThisSection++;
                VoxyDebugFluidStats.fluidQuad(RenderDataFactory.this.currentLvl);
            }


            int bufferIdx = type+(type==2?face:0);//Translucent, double side, directional
            // The final per-draw limit is applied after meshing. Never let an oversized
            // group write through the next group's native scratch space before that check.
            if (quadCounters[bufferIdx] >= SharedIndexBuffer.MAX_QUADS_PER_DRAW) {
                quadCounters[bufferIdx]++;
                return;
            }
            if (bufferIdx == 0 && waterBlend != null) {
                waterBlend.recordQuad(quadCounters[0], auxData >>> 3, quad & ~NEEDS_INWARD_COPY);
            }
            if (bufferIdx != 0 && (quad & SKY_RECORD_MASK) == SKY_RECORD_MASK) {
                int record = auxData >>> 3;
                long sky = cornerSkyRecords.getLong(record) & 0xFFFFFFFF00000000L;
                cornerSkyRecords.set(record, sky | (quad & 0xFFFFFFFFL));
                // The final distance depends on the sizes of preceding buckets.
                quad = (quad & 0xFFFFFFFF00000000L) | record;
            }
            long bufferOffset = (RenderDataFactory.this.quadCounters[bufferIdx]++)*8L + bufferIdx*8L*(1<<16);
            MemoryUtil.memPutLong(RenderDataFactory.this.quadBufferPtr + bufferOffset, quad);


            //Same local box, kept apart for water and for ground, so the two can be compared
            //in world space once the section is done (see the log at the end of the build).
            {
                int lx0, lx1, ly0, ly1, lz0, lz1;
                if (axis == 0) {
                    lx0 = x; lx1 = x + length; lz0 = z; lz1 = z + width; ly0 = auxPos; ly1 = auxPos;
                } else if (axis == 1) {
                    lx0 = x; lx1 = x + length; ly0 = z; ly1 = z + width; lz0 = auxPos; lz1 = auxPos;
                } else {
                    ly0 = x; ly1 = x + length; lz0 = z; lz1 = z + width; lx0 = auxPos; lx1 = auxPos;
                }
                if (this.fluidQuad) {
                    RenderDataFactory.this.fMinX = Math.min(RenderDataFactory.this.fMinX, lx0);
                    RenderDataFactory.this.fMaxX = Math.max(RenderDataFactory.this.fMaxX, lx1);
                    RenderDataFactory.this.fMinY = Math.min(RenderDataFactory.this.fMinY, ly0);
                    RenderDataFactory.this.fMaxY = Math.max(RenderDataFactory.this.fMaxY, ly1);
                    RenderDataFactory.this.fMinZ = Math.min(RenderDataFactory.this.fMinZ, lz0);
                    RenderDataFactory.this.fMaxZ = Math.max(RenderDataFactory.this.fMaxZ, lz1);
                } else {
                    RenderDataFactory.this.oMinX = Math.min(RenderDataFactory.this.oMinX, lx0);
                    RenderDataFactory.this.oMaxX = Math.max(RenderDataFactory.this.oMaxX, lx1);
                    RenderDataFactory.this.oMinY = Math.min(RenderDataFactory.this.oMinY, ly0);
                    RenderDataFactory.this.oMaxY = Math.max(RenderDataFactory.this.oMaxY, ly1);
                    RenderDataFactory.this.oMinZ = Math.min(RenderDataFactory.this.oMinZ, lz0);
                    RenderDataFactory.this.oMaxZ = Math.max(RenderDataFactory.this.oMaxZ, lz1);
                }
            }

            //Update AABB bounds
            if (axis == 0) {//Y
                RenderDataFactory.this.minY = Math.min(RenderDataFactory.this.minY, auxPos);
                RenderDataFactory.this.maxY = Math.max(RenderDataFactory.this.maxY, auxPos);

                RenderDataFactory.this.minX = Math.min(RenderDataFactory.this.minX, x);
                RenderDataFactory.this.maxX = Math.max(RenderDataFactory.this.maxX, x + length);

                RenderDataFactory.this.minZ = Math.min(RenderDataFactory.this.minZ, z);
                RenderDataFactory.this.maxZ = Math.max(RenderDataFactory.this.maxZ, z + width);
            } else if (axis == 1) {//Z
                RenderDataFactory.this.minZ = Math.min(RenderDataFactory.this.minZ, auxPos);
                RenderDataFactory.this.maxZ = Math.max(RenderDataFactory.this.maxZ, auxPos);

                RenderDataFactory.this.minX = Math.min(RenderDataFactory.this.minX, x);
                RenderDataFactory.this.maxX = Math.max(RenderDataFactory.this.maxX, x + length);

                RenderDataFactory.this.minY = Math.min(RenderDataFactory.this.minY, z);
                RenderDataFactory.this.maxY = Math.max(RenderDataFactory.this.maxY, z + width);
            } else {//X
                RenderDataFactory.this.minX = Math.min(RenderDataFactory.this.minX, auxPos);
                RenderDataFactory.this.maxX = Math.max(RenderDataFactory.this.maxX, auxPos);

                RenderDataFactory.this.minY = Math.min(RenderDataFactory.this.minY, x);
                RenderDataFactory.this.maxY = Math.max(RenderDataFactory.this.maxY, x + length);

                RenderDataFactory.this.minZ = Math.min(RenderDataFactory.this.minZ, z);
                RenderDataFactory.this.maxZ = Math.max(RenderDataFactory.this.maxZ, z + width);
            }
        }
    }

    private static final java.util.concurrent.atomic.AtomicInteger DEBUG_FLUID_SECTIONS = new java.util.concurrent.atomic.AtomicInteger();

    private final Mesher blockMesher = new Mesher();
    private final Mesher seondaryblockMesher = new Mesher();//Used for dual non-opaque geometry
    private final Mesher behindHolesMesher = new Mesher();//Used for the faces generateOpaqueFacesBehindHoles adds

    public RenderDataFactory(WorldEngine world, ModelFactory modelManager, boolean emitMeshlets) {
        this(world, modelManager, emitMeshlets, false);
    }
    public RenderDataFactory(WorldEngine world, ModelFactory modelManager, boolean emitMeshlets, boolean generateOccupancy) {
        this.world = world;
        this.modelMan = modelManager;
        this.waterBlend = modelManager.waterBlendRadius > 0 ? new WaterBiomeBlend(world, modelManager) : null;
        if (generateOccupancy && BUILD_OCCUPANCY_SET) {
            this.occupancy = new OccupancySet();
        } else {
            this.occupancy = null;
        }
    }

    private static long getQuadTyping(long metadata) {//2 bits
        return 0b111L&(0b000_000_010_100L>>(ModelQueries._isTranslucent(metadata)*6+ModelQueries._isDoubleSided(metadata)*3));
    }

    //The packed quad data carries the biome in bits 46..54, and packing clears those bits
    //when the block is not biome coloured. A plant that holds a fluid is exactly that
    //case, and the fluid mesher then swaps the plant's model for the water model while
    //the biome stays cleared: kelp and other untinted plants reset their water to biome
    //id 0, so those cells drew with another biome's water colour. Take the biome back
    //from the raw cell (sectionData index 2*i is the cell with raw index i).
    private long restoreFluidBiome(long quad, int rawIndex) {
        long biome = Mapper.getBiomeId(this.rawSectionData[rawIndex]);
        return (quad & ~(0x1FFL<<46)) | (biome<<46);
    }

    private static long packPartialQuadData(int modelId, long state, long metadata) {
        //This uses hardcoded data to shuffle things
        long lightAndBiome =  (state&((0x1FFL<<47)|(0xFFL<<56)))>>>1;
        lightAndBiome &= ~(ModelQueries._notIsBiomeColoured(metadata) * (0x1FFL << 46));//46 not 47 because is already shifted by 1 THIS WASTED 4 HOURS ;-; aaaaaAAAAAA
        lightAndBiome &= ~(ModelQueries._isFullyOpaque(metadata)*(0xFFL << 55));//If its fully opaque it always uses neighbor light?

        long quadData = lightAndBiome;
        //Bit 63 sits next to the light bits and goes to the faces that look into this block, see faceLighting
        quadData |= ModelQueries._darkensAdjacentFaces(metadata)<<63;
        quadData |= Integer.toUnsignedLong(modelId)<<26;
        quadData |= getQuadTyping(metadata);//Returns the typing already shifted by 1
        return quadData;
    }

    private int prepareSectionData(final long[] rawSectionData, boolean keepLeafLayers) {
        //Kept so a fluid quad can take its biome back from the real cell, see restoreFluidBiome.
        this.rawSectionData = rawSectionData;
        final var sectionData = this.sectionData;
        if (sectionData.length!=32*32*32*2) throw new IllegalStateException();
        if (rawSectionData.length!=32*32*32) throw new IllegalStateException();
        final var rawModelIds = this.modelMan._unsafeRawAccess();
        long opaque = 0;
        long notEmpty = 0;
        long pureFluid = 0;
        long partialFluid = 0;
        long holes = 0;

        int neighborAcquireMskAndFlags = 0;//-+x, -+z, -+y
        int i = 0;
        for (int q = 0; q < 512; q++) {
            for (int j = 0; j < 64; i++, j++) {
                i &= 32*32*32-1;
                long block = rawSectionData[i];//Get the block mapping
                int i2 = i * 2;
                i2 &= (32*32*32*2-1)^1;
                if (Mapper.isAir(block)) {//If it is air, just emit lighting
                    sectionData[i2] = (block & (0xFFL << 56)) >>> 1;
                    sectionData[i2 + 1] = 0;
                } else {
                    int modelId = rawModelIds[Mapper.getBlockId(block)];
                    if (modelId == -1) {//Failed, so just return error
                        return Mapper.getBlockId(block) | (1 << 31);
                    }
                    if (modelId == 0) {//modelId == 0, its basicly air so set it as air
                        sectionData[i2] = (block & (0xFFL << 56)) >>> 1;
                        sectionData[i2 + 1] = 0;
                    } else {
                        //TODO: cache the results of this, then link it to `block` do same optimization as SaveLoadSystem3

                        long modelMetadata = this.modelMan.getModelMetadataFromClientId(modelId);
                        if (keepLeafLayers) modelMetadata = ModelQueries.withLeafLayers(modelMetadata);

                        sectionData[i2] = packPartialQuadData(modelId, block, modelMetadata);
                        sectionData[i2 + 1] = modelMetadata;

                        notEmpty |= 1L << j;
                        opaque |= ModelQueries._isFullyOpaque(modelMetadata)<<j;
                        pureFluid |= ModelQueries._isFluid(modelMetadata)<<j;
                        partialFluid |= ModelQueries._containsFluid(modelMetadata)<<j;
                        holes |= ModelQueries._hasHolesDrawnOpaque(modelMetadata)<<j;
                    }
                }
            }
            if (notEmpty != 0) {
                neighborAcquireMskAndFlags |= getNeighborMsk(notEmpty, i);
                neighborAcquireMskAndFlags |= opaque!=0?(1<<6):0;//this becomes a jump, thanks java
                this.opaqueMasks[(i >> 5) - 2] = (int) opaque;
                this.opaqueMasks[(i >> 5) - 1] = (int) (opaque>>>32);
                long nonOpaque = (notEmpty^opaque)&~pureFluid;
                notEmpty = 0;
                opaque = 0;
                this.nonOpaqueMasks[(i >> 5) - 2] = (int) nonOpaque;
                this.nonOpaqueMasks[(i >> 5) - 1] = (int) (nonOpaque>>>32);
                long fluid = pureFluid|partialFluid;
                pureFluid = 0;
                partialFluid = 0;
                this.fluidMasks[(i >> 5) - 2] = (int) fluid;
                this.fluidMasks[(i >> 5) - 1] = (int) (fluid>>>32);
                this.holeMasks[(i >> 5) - 2] = (int) holes;
                this.holeMasks[(i >> 5) - 1] = (int) (holes>>>32);
                holes = 0;


            }
        }
        return neighborAcquireMskAndFlags;
    }

    private static int getNeighborMsk(long notEmpty, int i) {
        int packedEmpty = (int) ((notEmpty >>>32)| notEmpty);

        int neighborMsk = 0;
        //-+x
        neighborMsk += packedEmpty&1;//-x
        neighborMsk += (packedEmpty>>>30)&0b10;//+x

        //notEmpty = (notEmpty != 0)?1:0;
        neighborMsk += ((((i - 1) >> 10) == 0) ? 0b100 : 0)*(packedEmpty!=0?1:0);//-y
        neighborMsk += ((((i - 1) >> 10) == 31) ? 0b1000 : 0)*(packedEmpty!=0?1:0);//+y
        neighborMsk += (((((i - 33) >> 5) & 0x1F) == 0) ? 0b10000 : 0)*(((int) notEmpty)!=0?1:0);//-z
        neighborMsk += (((((i - 1) >> 5) & 0x1F) == 31) ? 0b100000 : 0)*((notEmpty >>>32)!=0?1:0);//+z
        return neighborMsk;
    }

    private void acquireNeighborData(WorldSection section, int msk) {
        //TODO: fixme!!! its probably more efficent to just access the raw section array on demand instead of copying it
        if ((msk&1)!=0) {//-x
            var sec = this.world.acquire(section.lvl, section.x - 1, section.y, section.z);
            //Note this is not thread safe! (but eh, fk it)
            var raw = sec._unsafeGetRawDataArray();
            for (int i = 0; i < 32*32; i++) {
                this.neighboringFaces[i] = raw[(i<<5)+31];//pull the +x faces from the section
            }
            sec.release(WorldSection.RELEASE_HINT_POSSIBLE_REUSE);
        }
        if ((msk&2)!=0) {//+x
            var sec = this.world.acquire(section.lvl, section.x + 1, section.y, section.z);
            //Note this is not thread safe! (but eh, fk it)
            var raw = sec._unsafeGetRawDataArray();
            for (int i = 0; i < 32*32; i++) {
                this.neighboringFaces[i+32*32] = raw[(i<<5)];//pull the -x faces from the section
            }
            sec.release(WorldSection.RELEASE_HINT_POSSIBLE_REUSE);
        }

        if ((msk&4)!=0) {//-y
            var sec = this.world.acquire(section.lvl, section.x, section.y - 1, section.z);
            //Note this is not thread safe! (but eh, fk it)
            var raw = sec._unsafeGetRawDataArray();
            for (int i = 0; i < 32*32; i++) {
                this.neighboringFaces[i+32*32*2] = raw[i|(0x1F<<10)];//pull the +y faces from the section
            }
            sec.release(WorldSection.RELEASE_HINT_POSSIBLE_REUSE);
        }
        if ((msk&8)!=0) {//+y
            var sec = this.world.acquire(section.lvl, section.x, section.y + 1, section.z);
            //Note this is not thread safe! (but eh, fk it)
            var raw = sec._unsafeGetRawDataArray();
            for (int i = 0; i < 32*32; i++) {
                this.neighboringFaces[i+32*32*3] = raw[i];//pull the -y faces from the section
            }
            sec.release(WorldSection.RELEASE_HINT_POSSIBLE_REUSE);
        }

        if ((msk&16)!=0) {//-z
            var sec = this.world.acquire(section.lvl, section.x, section.y, section.z - 1);
            //Note this is not thread safe! (but eh, fk it)
            var raw = sec._unsafeGetRawDataArray();
            for (int i = 0; i < 32*32; i++) {
                this.neighboringFaces[i+32*32*4] = raw[Integer.expand(i,0b11111_00000_11111)|(0x1F<<5)];//pull the +z faces from the section
            }
            sec.release(WorldSection.RELEASE_HINT_POSSIBLE_REUSE);
        }
        if ((msk&32)!=0) {//+z
            var sec = this.world.acquire(section.lvl, section.x, section.y, section.z + 1);
            //Note this is not thread safe! (but eh, fk it)
            var raw = sec._unsafeGetRawDataArray();
            for (int i = 0; i < 32*32; i++) {
                this.neighboringFaces[i+32*32*5] = raw[Integer.expand(i,0b11111_00000_11111)];//pull the -z faces from the section
            }
            sec.release(WorldSection.RELEASE_HINT_POSSIBLE_REUSE);
        }
    }

    //The light bits and bit 63, the flag that the block in front darkens the face (ModelQueries._darkensAdjacentFaces).
    // Every (x & LM) of the mesher moves the flag with the light, so a face takes it from the block it looks into.
    // Mesher.putNext then replaces the flag with the face's shade level (withAdjacentShadeLevel)
    private static final long LM = (0x1FFL<<55);
    private static final long LIGHT_BITS = (0xFFL<<55);
    private static final long DARKENS_BIT = (1L<<63);

    //The light of a face comes from its own block or from the block in front, the darkening flag always from the block
    // in front, as Sodium shades a face by the block it looks into
    private static long faceLighting(boolean usesSelfLighting, long self, long front) {
        return ((usesSelfLighting?self:front)&LIGHT_BITS) | (front&DARKENS_BIT);
    }

    //The light and darkening flag of a voxel from the neighbouring section, packed as packPartialQuadData packs them
    // inside a section. neighborMeta is the voxel's model metadata, 0 for air
    private static long neighborLighting(long neighborId, long neighborMeta) {
        return ((neighborId&(0xFFL<<56))>>>1) | (ModelQueries._darkensAdjacentFaces(neighborMeta)<<63);
    }

    private long neighborLighting(long neighborId) {
        return neighborLighting(neighborId, this.metadataOfNeighborBlock(neighborId));
    }

    //Sodium's smooth lighting shades each corner of a face by the mean of four blocks: the block in front, its two
    // neighbours along the face's edges at that corner, and the block diagonal to it (AoFaceData.initLightData).
    // Each counts 0.2 if its shade brightness is below 1 (any block with a full collision shape) and 1 otherwise; the
    // diagonal counts as its two neighbours do when both are opaque. So the face behind a lone slime block gets about
    // 0.8, the face behind the edge of an ice sheet 0.6 on one side and 0.2 on the other, and the face behind the inside
    // of the sheet 0.2. For a flat quad, count the darkening samples of the four corners (4 to 16) and
    // pick the nearest of three levels, which the shader turns into Sodium's mean for its case: 0.8 behind a lone block,
    // 0.4 behind the edge of a sheet and 0.2 behind its inside (computeAdjacentBlockShade in quad_util.glsl).
    // The level replaces the darkening flag: bits 63 and 44 together, 0 for a face that nothing in front darkens.
    // Bit 44 is also SAME_FLUID_ABOVE, which only a side face of an opaque fluid such as lava carries; Sodium lights
    // those fluids flat, so their quads keep the flag alone and their bit 44 keeps meaning SAME_FLUID_ABOVE:
    // withAdjacentShadeLevel returns the quads of opaque fluids unchanged.
    private static final long SHADE_LEVEL_LOW_BIT = 1L<<44;
    // Full-resolution Vulkan leaves and solids reuse bits 42 and 43 from the translucent pass.
    // With bit 42 set, bit 63 holds the shared center sample. Bit 43 replaces the size byte
    // with four corner counts on a unit face. Bit 44 then signals a separate skylight record.
    // Without bit 43, bit 44 means all three neighbors darken every corner.
    private static final long CORNER_LIGHTING = 1L << 42;
    private static final long CORNER_COUNTS = 1L << 43;
    private static final long SKY_RECORD_MASK = CORNER_LIGHTING | CORNER_COUNTS | SHADE_LEVEL_LOW_BIT;
    private static final int SKY_SHIFT = 2;
    private static final int NEIGHBOR_DARKENS = 1;
    private static final int NEIGHBOR_IS_OPAQUE = 2;
    private static final int NEIGHBOR_NOT_READABLE = -1;
    private final int[] shadeSides = new int[4];

    private long withAdjacentShadeLevel(long data, int axis, int ownerLayer, int cellIndex, boolean cornerLighting) {
        int modelId = (int) ((data>>>26)&0xFFFF);
        long meta = this.modelMan.getModelMetadataFromClientId(modelId);
        if (ModelQueries.isFluid(meta) && !ModelQueries.isTranslucent(meta)) {
            return data;
        }
        //The cell index counts columns then rows, as emitQuad reads them: on the Y faces x then z, on the Z faces x then
        // y, on the X faces z then y. The block in front lies one step past the owner, on the face's side
        int column = cellIndex&31;
        int row = (cellIndex>>5)&31;
        int frontLayer = ownerLayer + ((data&1) != 0?1:-1);
        int frontX = axis == 2 ? frontLayer : column;
        int frontY = axis == 0 ? frontLayer : row;
        int frontZ = axis == 0 ? row : (axis == 1 ? frontLayer : column);
        //The two directions along the face: u is x on the Y and Z faces and y on the X faces, v is z on the Y and X
        // faces and y on the Z faces
        int uX = axis == 2 ? 0 : 1, uY = axis == 2 ? 1 : 0;
        int vY = axis == 1 ? 1 : 0, vZ = axis == 1 ? 0 : 1;

        int centerSky = (int) (data >>> 55) & 15;
        int[] sides = this.shadeSides;//-u, +u, -v, +v
        for (int i = 0; i < 4; i++) {
            int step = (i&1) == 0 ? -1 : 1;
            int alongU = i < 2 ? step : 0, alongV = i < 2 ? 0 : step;
            sides[i] = this.shadeNeighborAt(frontX + alongU*uX, frontY + alongU*uY + alongV*vY, frontZ + alongV*vZ);
            // At a section edge, use the center sample for an unreadable side.
            if (sides[i] == NEIGHBOR_NOT_READABLE) {
                sides[i] = (centerSky << SKY_SHIFT) | ((data & DARKENS_BIT) != 0 ? NEIGHBOR_DARKENS : 0);
            }
        }
        int darkSamples = 4;//The block in front, at each of the four corners
        for (int side : sides) {
            darkSamples += (side&NEIGHBOR_DARKENS) != 0 ? 2 : 0;//Each neighbour along an edge serves two corners
        }
        int cornerCounts = 0;
        int skySums = 0;
        for (int i = 0; i < 4; i++) {
            int sideU = sides[i&1], sideV = sides[2 + (i>>1)];
            int alongU = (i&1) == 0 ? -1 : 1, alongV = (i&2) == 0 ? -1 : 1;
            int diagonal = this.shadeNeighborAt(frontX + alongU*uX, frontY + alongU*uY + alongV*vY, frontZ + alongV*vZ);
            boolean bothSidesOpaque = (sideU&sideV&NEIGHBOR_IS_OPAQUE) != 0;
            boolean darkens = bothSidesOpaque || (diagonal == NEIGHBOR_NOT_READABLE
                    ? (sideU&sideV&NEIGHBOR_DARKENS) != 0
                    : (diagonal&NEIGHBOR_DARKENS) != 0);
            darkSamples += darkens ? 1 : 0;
            if (cornerLighting) {
                int count = (sideU & NEIGHBOR_DARKENS) + (sideV & NEIGHBOR_DARKENS) + (darkens ? 1 : 0);
                // The shader numbers corners as 2*u + v. The loop visits them as u + 2*v.
                int corner = 2 * (i & 1) + (i >> 1);
                cornerCounts |= count << (2 * corner);
                int skyDiagonal = diagonal == NEIGHBOR_NOT_READABLE ? centerSky << SKY_SHIFT
                        : bothSidesOpaque ? sideU : diagonal;
                int sky = cornerSky(centerSky, sideU >>> SKY_SHIFT, sideV >>> SKY_SHIFT, skyDiagonal >>> SKY_SHIFT);
                skySums |= sky << (8 * corner);
            }
        }
        if (cornerLighting) return packCornerShade(data, cornerCounts, cellIndex, skySums, centerSky);
        //darkSamples/16 of the samples darken, so Sodium's mean shade is 1 - 0.8*darkSamples/16. A lone block darkens 4
        // (level 1), the edge of a sheet 12 (level 2), the inside of a sheet 16 (level 3). 8, a row one block wide, and
        // 14 lie halfway between two of them and take the darker level
        long level = darkSamples < 8 ? 1 : (darkSamples < 14 ? 2 : 3);
        return (data&~(DARKENS_BIT|SHADE_LEVEL_LOW_BIT)) | ((level>>1)<<63) | ((level&1)<<44);
    }

    // Sodium replaces missing samples with the dimmest nonzero light before averaging.
    private static int cornerSky(int center, int u, int v, int diagonal) {
        int sum = center + u + v + diagonal;
        if (sum == 0 || (center != 0 && u != 0 && v != 0 && diagonal != 0)) return sum;
        int floor = Math.min(Math.min(center == 0 ? 15 : center, u == 0 ? 15 : u),
                Math.min(v == 0 ? 15 : v, diagonal == 0 ? 15 : diagonal));
        return Math.max(center, floor) + Math.max(u, floor) + Math.max(v, floor) + Math.max(diagonal, floor);
    }

    private long packCornerShade(long data, int cornerCounts, int cellIndex, int skySums, int centerSky) {
        if (skySums != centerSky * 4 * 0x01010101) {
            int record = this.cornerSkyRecords.size();
            if (record >= (1 << 23)) throw new IllegalStateException("Corner sky index exceeds 23 bits");
            // The unique index prevents merges. emitQuad fills in the position around the corner counts.
            this.cornerSkyRecords.add(((long) skySums << 32) | ((long) cornerCounts << 3));
            return data | SKY_RECORD_MASK | ((long) record << 3);
        }
        // Bit 63 already holds the center sample. Uniform extremes can still merge.
        long face = (data & ~SHADE_LEVEL_LOW_BIT) | CORNER_LIGHTING;
        if (cornerCounts == 0) return face;
        if (cornerCounts == 0xFF) return face | SHADE_LEVEL_LOW_BIT;

        // Keep each face separate until emitQuad replaces the cell index with its position.
        return face | CORNER_COUNTS | ((long) cornerCounts << 3) | ((long) cellIndex << 11);
    }

    //NEIGHBOR_DARKENS and NEIGHBOR_IS_OPAQUE for the block at x, y, z of this section, which may lie one step into a
    // neighbouring section across one of its faces. NEIGHBOR_NOT_READABLE where it lies across an edge or a corner,
    // in a section of which no block is loaded here
    private int shadeNeighborAt(int x, int y, int z) {
        boolean xOut = x < 0 || x > 31, yOut = y < 0 || y > 31, zOut = z < 0 || z > 31;
        long meta, voxel;
        if (!xOut && !yOut && !zOut) {
            int index = (y<<10)|(z<<5)|x;
            meta = this.sectionData[index*2 + 1];
            voxel = this.rawSectionData[index];
        } else if (xOut && !yOut && !zOut) {
            voxel = this.neighboringFaces[(x < 0 ? 0 : 32*32) + y*32 + z];
            meta = this.metadataOfNeighborBlock(voxel);
        } else if (yOut && !xOut && !zOut) {
            voxel = this.neighboringFaces[(y < 0 ? 32*32*2 : 32*32*3) + z*32 + x];
            meta = this.metadataOfNeighborBlock(voxel);
        } else if (zOut && !xOut && !yOut) {
            voxel = this.neighboringFaces[(z < 0 ? 32*32*4 : 32*32*5) + y*32 + x];
            meta = this.metadataOfNeighborBlock(voxel);
        } else {
            return NEIGHBOR_NOT_READABLE;
        }
        return (int) ModelQueries._hasShadeBrightnessBelowOne(meta)*NEIGHBOR_DARKENS
                | (int) ModelQueries._isFullyOpaque(meta)*NEIGHBOR_IS_OPAQUE
                | (((int) (voxel >>> 56) & 15) << SKY_SHIFT);
    }

    //Whether a non-opaque face is hidden by a neighbour of the same model. Some faces stay, as Sodium draws their quads
    // there: between two connected panes or bars, the glass sheet or the bars near the block's middle, and between
    // stacked ones that connect on all four sides, the edges on their top and bottom
    private static boolean faceCulledBySameModel(long meta, int face) {
        return ModelQueries.cullsSame(meta) && !ModelQueries.faceShowsNextToEqualBlock(meta, face);
    }

    private static boolean shouldMeshNonOpaqueBlockFace(int face, long quad, long meta, long neighborQuad, long neighborMeta) {
        if (((quad^neighborQuad)&(0xFFFFL<<26))==0 && (DISABLE_CULL_SAME_OCCLUDES || faceCulledBySameModel(meta, face))) return false;//This is a hack, if the neigbor and this are the same, dont mesh the face// TODO: FIXME
        if (!ModelQueries.faceExists(meta, face)) return false;//Dont mesh if no face
        if (ModelQueries.faceCanBeOccluded(meta, face)) //TODO: maybe enable this
          if (ModelQueries.faceOccludes(neighborMeta, face^1)) return false;
        return true;
    }

    private static void meshNonOpaqueFace(int face, long quad, long meta, long neighborQuad, long neighborMeta, Mesher mesher) {
        if (shouldMeshNonOpaqueBlockFace(face, quad, meta, neighborQuad, neighborMeta)) {
            boolean selfLit = ModelQueries.faceUsesSelfLighting(meta, face);
            mesher.putNext(applyQuadLight(
                    (long) (face&1) |
                    (quad&~LM) |
                    faceLighting(selfLit, quad, neighborQuad),
                    meta,
                    selfLit?0:neighborMeta));
        } else {
            mesher.skip(1);
        }
    }

    private static long applyQuadLight(long quad, long selfmeta) {
        final long BLMSK = 0xFL<<(55+4);//block light mask
        long bl = quad&BLMSK;
        bl = Math.max(bl, ModelQueries.lightEmission(selfmeta)<<(55+4));
        quad &= ~(BLMSK);
        quad |= bl;
        return quad;
    }

    //Light for a face lit by the block it looks into, such as lava. The face takes that block's stored light,
    // and its block light is raised to that block's own emission too, as vanilla does for the block it samples
    // (LightCoordsUtil.getLightCoords). With settled light the stored block light of a lava cell is already its
    // emission, so this changes nothing. It matters when a section is ingested before the light engine has caught
    // up, as when a block change ingests a section at once: a stone face at the rim of a newly filled lava pool
    // then came out black (FIX-C game test, run 3)
    private static long applyQuadLight(long quad, long selfMeta, long neighborMeta) {
        return applyQuadLight(applyQuadLight(quad, selfMeta), neighborMeta);
    }

    private void generateYZOpaqueInnerGeometry(int axis) {
        for (int layer = 0; layer < 31; layer++) {
            this.blockMesher.auxiliaryPosition = layer;
            int cSkip = 0;
            for (int other = 0; other < 32; other++) {
                int pidx = axis==0 ?(layer*32+other):(other*32+layer);
                int skipAmount = axis==0?32:1;

                int current = this.opaqueMasks[pidx];
                int next = this.opaqueMasks[pidx + skipAmount];

                int msk = current ^ next;
                if (msk == 0) {
                    cSkip += 32;
                    continue;
                }

                this.blockMesher.skip(cSkip);
                cSkip = 0;

                int faceForwardMsk = msk & current;
                int cIdx = -1;
                while (msk != 0) {
                    int index = Integer.numberOfTrailingZeros(msk);//Is also the x-axis index
                    int delta = index - cIdx - 1;
                    cIdx = index; //index--;
                    if (delta != 0) this.blockMesher.skip(delta);
                    msk &= ~Integer.lowestOneBit(msk);

                    int facingForward = ((faceForwardMsk >> index) & 1);

                    {
                        int idx = index + (pidx*32);
                        int shift = skipAmount * 32 * 2;

                        //Flip data with respect to facing direction
                        int iA = idx * 2 + (facingForward == 1 ? 0 : shift);
                        int iB = idx * 2 + (facingForward == 1 ? shift : 0);

                        long selfModel = this.sectionData[iA];
                        long selfMeta  = this.sectionData[iA+1];
                        long nextModel = this.sectionData[iB];
                        long nextMeta  = this.sectionData[iB + 1];

                        //Check if next culls this face
                        if (CHECK_NEIGHBOR_FACE_OCCLUSION) {
                            long neighbor = nextMeta;
                            boolean culls = false;
                            culls |= ((selfModel^nextModel)&(0xFFFFL<<26))==0&&ModelQueries.cullsSame(neighbor);
                            culls |= ModelQueries.faceOccludes(neighbor, (axis << 1) | (1 - facingForward));
                            if (culls) {
                                this.blockMesher.skip(1);
                                continue;
                            }
                        }

                        this.blockMesher.putNext(
                            applyQuadLight(
                                ((long) facingForward) |//Facing
                                (selfModel&~LM) |
                                (nextModel&LM),//Apply lighting
                                selfMeta,
                                nextMeta
                            ));
                    }
                }

                this.blockMesher.endRow();
            }
            this.blockMesher.finish();
        }
    }

    private void generateYZOpaqueOuterGeometry(int axis) {
        this.blockMesher.doAuxiliaryFaceOffset = false;
        //Hacky generate section side faces (without check neighbor section)
        for (int side = 0; side < 2; side++) {//-, +
            int layer = side == 0 ? 0 : 31;
            this.blockMesher.auxiliaryPosition = layer;
            int cSkips = 0;
            for (int other = 0; other < 32; other++) {
                int pidx = axis == 0 ? (layer * 32 + other) : (other * 32 + layer);
                int msk = this.opaqueMasks[pidx];
                if (msk == 0) {
                    cSkips += 32;
                    continue;
                }

                this.blockMesher.skip(cSkips);
                cSkips = 0;

                int cIdx = -1;
                while (msk != 0) {
                    int index = Integer.numberOfTrailingZeros(msk);//Is also the x-axis index
                    int delta = index - cIdx - 1;
                    cIdx = index; //index--;
                    if (delta != 0) this.blockMesher.skip(delta);
                    msk &= ~Integer.lowestOneBit(msk);

                    {
                        int idx = index + (pidx * 32);


                        int neighborIdx = ((axis+1)*32*32 * 2)+(side)*32*32;
                        long neighborId = this.neighboringFaces[neighborIdx + (other*32) + index];
                        long A = this.sectionData[idx * 2];
                        long selfMeta = this.sectionData[idx * 2 +1];

                        int nib = Mapper.getBlockId(neighborId);
                        long neighborMeta = 0;//Air
                        if (nib != 0) {//Not air
                            //FIXME need to use selfMeta to check for if it can be culled against this block

                            int cid = this.modelMan.getModelId(nib);
                            long meta = this.modelMan.getModelMetadataFromClientId(cid);
                            neighborMeta = meta;
                            if (ModelQueries.isFullyOpaque(meta)) {//Dont mesh this face
                                this.blockMesher.skip(1);
                                continue;
                            }

                            //This very funnily causes issues when not combined with meshing non full opaque geometry
                            //TODO:FIXME, when non opaque geometry is added
                            if (CHECK_NEIGHBOR_FACE_OCCLUSION) {
                                boolean culls = false;
                                culls |= cid==((A>>26)&0xFFFF)&&ModelQueries.cullsSame(meta);
                                culls |= ModelQueries.faceOccludes(meta, (axis << 1) | (1 - side));
                                if (culls) {
                                    this.blockMesher.skip(1);
                                    continue;
                                }
                            }
                        }



                        this.blockMesher.putNext(applyQuadLight(
                                ((side == 0) ? 0L : 1L) |
                                (A&~LM) |
                                neighborLighting(neighborId, neighborMeta),
                                selfMeta,
                                neighborMeta
                                )
                        );
                    }
                }
                this.blockMesher.endRow();
            }

            this.blockMesher.finish();
        }
        this.blockMesher.doAuxiliaryFaceOffset = true;
    }

    //Sodium draws some translucent fluid faces a second time, facing inward, so that the fluid surface can be seen from
    // inside the fluid (DefaultFluidRenderer.render). While meshing, NEEDS_INWARD_COPY marks such a face. Being part of
    // the quad data, it keeps the greedy mesher from merging faces with and without a copy.
    // copyTranslucentQuadsFarToNear clears it and writes the copy as a second quad marked IS_INWARD_COPY. The shader
    // draws a fluid face only from the front and its copy only from behind (isDroppedFromBehind in quads3.vert), and
    // both are fluid quads, so on Vulkan the fluid pass still blends one of them per pixel.
    // Only a translucent face can be marked, so the mark only ever reaches the translucent bucket
    private static final long NEEDS_INWARD_COPY = 1L<<43;
    private static final long IS_INWARD_COPY = 1L<<42;

    //Sodium leaves out the inward copy of a top or side face where the block in front shows the fluid overlay texture.
    // For the top face it also searches the connected fluid around the block for an open surface, which is not done
    // here: water under ice or glass gets no copy, even within a block or two of open water.
    private static long inwardCopyOfFace(long fluidQuad, long fluidMeta, long frontMeta) {
        boolean isTranslucentFluidFace = (fluidQuad&0b110L) == 0 && ModelQueries.isTranslucent(fluidMeta);
        return (isTranslucentFluidFace && !ModelQueries.showsFluidOverlay(frontMeta))?NEEDS_INWARD_COPY:0;
    }

    //Sodium writes the inward copy of a bottom face only where the block below does not show the fluid overlay texture
    // and one of the four blocks beside the block below holds the same fluid
    private long inwardCopyOfBottomFace(long fluidQuad, long fluidMeta, long belowMeta, int belowX, int belowY, int belowZ) {
        if (inwardCopyOfFace(fluidQuad, fluidMeta, belowMeta) == 0) {
            return 0;
        }
        int fluidModelId = (int) ((fluidQuad>>26)&0xFFFF);
        boolean sameFluidBeside =
                this.fluidModelIdAt(belowX-1, belowY, belowZ) == fluidModelId ||
                this.fluidModelIdAt(belowX+1, belowY, belowZ) == fluidModelId ||
                this.fluidModelIdAt(belowX, belowY, belowZ-1) == fluidModelId ||
                this.fluidModelIdAt(belowX, belowY, belowZ+1) == fluidModelId;
        return sameFluidBeside?NEEDS_INWARD_COPY:0;
    }

    //The bottom face of a fluid in the lowest layer looks into the section below, of which only the top layer is loaded.
    // A block beside the block below that lies outside that layer counts as holding no fluid.
    private long inwardCopyOfBottomFaceIntoSectionBelow(long fluidQuad, long fluidMeta, long belowId, int belowX, int belowZ) {
        if (inwardCopyOfFace(fluidQuad, fluidMeta, this.metadataOfNeighborBlock(belowId)) == 0) {
            return 0;
        }
        int fluidModelId = (int) ((fluidQuad>>26)&0xFFFF);
        final int topLayerOfSectionBelow = 32*32*2;
        boolean sameFluidBeside =
                (belowX != 0  && this.fluidModelIdOfNeighborBlock(this.neighboringFaces[topLayerOfSectionBelow + belowZ*32 + belowX-1]) == fluidModelId) ||
                (belowX != 31 && this.fluidModelIdOfNeighborBlock(this.neighboringFaces[topLayerOfSectionBelow + belowZ*32 + belowX+1]) == fluidModelId) ||
                (belowZ != 0  && this.fluidModelIdOfNeighborBlock(this.neighboringFaces[topLayerOfSectionBelow + (belowZ-1)*32 + belowX]) == fluidModelId) ||
                (belowZ != 31 && this.fluidModelIdOfNeighborBlock(this.neighboringFaces[topLayerOfSectionBelow + (belowZ+1)*32 + belowX]) == fluidModelId);
        return sameFluidBeside?NEEDS_INWARD_COPY:0;
    }

    //The model id of the fluid in a block of this section, or of the section beside it in x or z; -1 if it holds none
    private int fluidModelIdAt(int x, int y, int z) {
        if (x < 0) return this.fluidModelIdOfNeighborBlock(this.neighboringFaces[y*32+z]);
        if (x > 31) return this.fluidModelIdOfNeighborBlock(this.neighboringFaces[32*32 + y*32+z]);
        if (z < 0) return this.fluidModelIdOfNeighborBlock(this.neighboringFaces[32*32*4 + y*32+x]);
        if (z > 31) return this.fluidModelIdOfNeighborBlock(this.neighboringFaces[32*32*5 + y*32+x]);
        int idx = (y<<10)|(z<<5)|x;
        long meta = this.sectionData[idx*2+1];
        int modelId = (int) ((this.sectionData[idx*2]>>26)&0xFFFF);
        return this.fluidModelIdOf(modelId, meta);
    }

    private int fluidModelIdOfNeighborBlock(long neighborId) {
        int blockId = Mapper.getBlockId(neighborId);
        int modelId = blockId == 0 ? 0 : this.modelMan.getModelId(blockId);
        //Model 0 counts as air, as in prepareSectionData
        if (modelId == 0) {
            return -1;
        }
        return this.fluidModelIdOf(modelId, this.modelMan.getModelMetadataFromClientId(modelId));
    }

    private int fluidModelIdOf(int modelId, long meta) {
        if (ModelQueries.isFluid(meta)) {
            return modelId;
        }
        if (ModelQueries.containsFluid(meta)) {
            return this.modelMan.getFluidClientStateId(modelId);
        }
        return -1;
    }

    //The model metadata of a block in a neighbouring section; 0, as for air, if it has no model
    private long metadataOfNeighborBlock(long neighborId) {
        int blockId = Mapper.getBlockId(neighborId);
        int modelId = blockId == 0 ? 0 : this.modelMan.getModelId(blockId);
        //Model 0 counts as air, as in prepareSectionData
        return modelId == 0 ? 0 : this.modelMan.getModelMetadataFromClientId(modelId);
    }

    //Vanilla fills a fluid block to its top where the block above holds the same fluid (FlowingFluid.getHeight), as in
    // every block of a fall but the top one. The shader draws the top edge of a fluid face at the surface height, below
    // the top of its cell (getQuadCornerPos in lod/quad_util.glsl), and the fluid mesher makes no face between two fluid
    // blocks. So where a side face ended below a block of the same fluid, a band as tall as that drop stayed open: at
    // the top of a lava fall, at each section border and merge limit inside it, and at its foot.
    //SAME_FLUID_ABOVE marks a side face of a block whose block above holds the same fluid, and the shader keeps the top
    // edge of such a face at the top of its cell. Being part of the quad data, it keeps the greedy mesher from merging
    // faces with and without it. Only an opaque fluid such as lava is marked. A translucent fluid grows past its cells,
    // which covers the band (FLUID_EDGE_EPSILON in lod/fluid.glsl), so water keeps the quads it had
    private static final long SAME_FLUID_ABOVE = 1L<<44;

    //SAME_FLUID_ABOVE for a side face of the opaque fluid in block x, y, z of this section, or 0
    private long sameFluidAboveMark(long fluidMeta, int x, int y, int z) {
        return !ModelQueries.isTranslucent(fluidMeta) && this.holdsSameFluidAbove(x, y, z) ? SAME_FLUID_ABOVE : 0;
    }

    //Whether the side face of the opaque fluid in block x, y, z of this section, toward the block beside it at besideX,
    // y, besideZ, is a foot face. At the foot of a fall, a block with the same fluid above stands beside a block of that
    // fluid with none above, whose surface the shader draws below the top of its cell. The fluid mesher makes no face
    // between the two, so the band between that surface and the top of the cell was open. A foot face is the side face
    // of the first block toward the second; it is marked SAME_FLUID_ABOVE, and below the surface it lies inside the
    // fluid. The block beside may lie in the section beside this one. Where the block above it cannot be read (it lies
    // beside and above this section), the face is kept: inside a fluid that fills both blocks it cannot be seen
    private boolean isFootFace(long fluidMeta, int x, int y, int z, int besideX, int besideZ) {
        if (ModelQueries.isTranslucent(fluidMeta) || !this.holdsSameFluidAbove(x, y, z)) {
            return false;
        }
        Fluid fluid = this.fluidAt(x, y, z);
        return this.fluidAt(besideX, y, besideZ) == fluid && this.fluidAt(besideX, y + 1, besideZ) != fluid;
    }

    //Whether block x, y, z of this section and the block above it hold the same fluid, as FlowingFluid.hasSameAbove
    // tests it. The fluid masks rule most blocks out before the block states are read
    private boolean holdsSameFluidAbove(int x, int y, int z) {
        if (((this.fluidMaskAbove(y, z) >>> x) & 1) == 0) {
            return false;
        }
        Fluid fluid = this.fluidAt(x, y, z);
        return fluid != Fluids.EMPTY && fluid == this.fluidAt(x, y + 1, z);
    }

    //Which blocks of row y + 1, z hold a fluid, as a mask over x. For the top row, y = 31, that row is the bottom layer
    // of the section above. acquireNeighborData loads it whenever the top layer of this section holds a block, as it
    // does for any caller here, which asks about a fluid block. It is read on first use, once per section
    private int fluidMaskAbove(int y, int z) {
        if (y < 31) {
            return this.fluidMasks[(y + 1)*32 + z];
        }
        if (!this.fluidMasksOfSectionAboveRead) {
            for (int row = 0; row < 32; row++) {
                int mask = 0;
                for (int x = 0; x < 32; x++) {
                    boolean holdsFluid = this.fluidModelIdOfNeighborBlock(this.neighboringFaces[32*32*3 + row*32 + x]) != -1;
                    mask |= (holdsFluid ? 1 : 0) << x;
                }
                this.fluidMasksOfSectionAbove[row] = mask;
            }
            this.fluidMasksOfSectionAboveRead = true;
        }
        return this.fluidMasksOfSectionAbove[z];
    }

    //The fluid in block x, y, z, read from this section, from the loaded layer of the section beside it in x or z, or
    // from the loaded layer of the section above it. Fluids.EMPTY if the block holds no fluid; null if it lies beside
    // and above this section at once, where nothing is loaded
    private Fluid fluidAt(int x, int y, int z) {
        boolean besideInXOrZ = x < 0 || x > 31 || z < 0 || z > 31;
        long block;
        if (y > 31) {
            if (besideInXOrZ) {
                return null;
            }
            block = this.neighboringFaces[32*32*3 + z*32 + x];
        } else if (x < 0) {
            block = this.neighboringFaces[y*32 + z];
        } else if (x > 31) {
            block = this.neighboringFaces[32*32 + y*32 + z];
        } else if (z < 0) {
            block = this.neighboringFaces[32*32*4 + y*32 + x];
        } else if (z > 31) {
            block = this.neighboringFaces[32*32*5 + y*32 + x];
        } else {
            block = this.rawSectionData[(y<<10)|(z<<5)|x];
        }
        int blockId = Mapper.getBlockId(block);
        if (blockId == 0) {
            return Fluids.EMPTY;
        }
        return this.world.getMapper().getBlockStateFromBlockId(blockId).getFluidState().getType();
    }

    private void generateYZFluidInnerGeometry(int axis) {
        for (int layer = 0; layer < 31; layer++) {
            this.blockMesher.auxiliaryPosition = layer;
            int cSkip = 0;
            for (int other = 0; other < 32; other++) {
                int pidx = axis==0 ?(layer*32+other):(other*32+layer);
                int skipAmount = axis==0?32:1;

                //TODO: this needs to take into account opaqueMasks to not mesh any faces with it set
                int current = this.fluidMasks[pidx];
                int next = this.fluidMasks[pidx + skipAmount];

                int msk = (current | this.opaqueMasks[pidx]) ^ (next | this.opaqueMasks[pidx + skipAmount]);
                msk &= current|next;
                int faceForwardMsk = msk & current;

                //Side faces between two fluid blocks that may be foot faces (isFootFace): one block has a fluid above
                // and the other has none. Here other is y and layer is z
                int footFaceMsk = 0;
                if (axis == 1 && (current & next) != 0) {
                    int currentHasFluidAbove = this.fluidMaskAbove(other, layer);
                    int nextHasFluidAbove = this.fluidMaskAbove(other, layer + 1);
                    int footFacesForward = current & next & currentHasFluidAbove & ~nextHasFluidAbove;
                    int footFacesBackward = current & next & nextHasFluidAbove & ~currentHasFluidAbove;
                    footFaceMsk = footFacesForward | footFacesBackward;
                    faceForwardMsk |= footFacesForward;
                    msk |= footFaceMsk;
                }

                if (msk == 0) {
                    cSkip += 32;
                    continue;
                }

                this.blockMesher.skip(cSkip);
                cSkip = 0;

                int cIdx = -1;
                while (msk != 0) {
                    int index = Integer.numberOfTrailingZeros(msk);//Is also the x-axis index
                    int delta = index - cIdx - 1;
                    cIdx = index; //index--;
                    if (delta != 0) this.blockMesher.skip(delta);
                    msk &= ~Integer.lowestOneBit(msk);

                    int facingForward = ((faceForwardMsk >> index) & 1);

                    {
                        int idx = index + (pidx*32);

                        int a = idx*2;
                        int b = (idx + skipAmount * 32) * 2;

                        //Flip data with respect to facing direction
                        int ai = facingForward == 1 ? a : b;
                        int bi = facingForward == 1 ? b : a;

                        //TODO: check if must cull against next entries face
                        if (CHECK_NEIGHBOR_FACE_OCCLUSION) {//TODO:SELF OCCLUSION
                            if (ModelQueries.faceOccludes(this.sectionData[bi + 1], (axis << 1) | (1 - facingForward))) {
                                this.blockMesher.skip(1);
                                continue;
                            }
                        }

                        long A = this.sectionData[ai];
                        long Am = this.sectionData[ai+1];
                        //If it isnt a fluid but contains one,
                        if (ModelQueries.containsFluid(Am)) {
                            int modelId = (int) ((A>>26)&0xFFFF);
                            A &= ~(0xFFFFL<<26);
                            int fluidId = this.modelMan.getFluidClientStateId(modelId);
                            A |= Integer.toUnsignedLong(fluidId)<<26;
                            Am = this.modelMan.getModelMetadataFromClientId(fluidId);

                            //Update quad typing info
                            A &= ~0b110L; A |= getQuadTyping(Am);
                            A = this.restoreFluidBiome(A, ai>>1);
                        }

                        //For a side face (axis 1) the block that owns the face is at x index, y other and z aZ
                        int aZ = layer + (1 - facingForward);
                        int bZ = layer + facingForward;
                        if (((footFaceMsk >> index) & 1) != 0 && !this.isFootFace(Am, index, other, aZ, index, bZ)) {
                            this.blockMesher.skip(1);
                            continue;
                        }
                        long sameFluidAbove = axis == 1 ? this.sameFluidAboveMark(Am, index, other, aZ) : 0;

                        long lighter = this.sectionData[bi];
                        //if (!ModelQueries.faceUsesSelfLighting(Am, facingForward|(axis*2))) {//TODO: check this is right
                        //    lighter = this.sectionData[bi];
                        //}

                        long inwardCopy;
                        if (axis == 0 && facingForward == 0) {
                            inwardCopy = this.inwardCopyOfBottomFace(A, Am, this.sectionData[bi+1], index, layer, other);
                        } else {
                            inwardCopy = inwardCopyOfFace(A, Am, this.sectionData[bi+1]);
                        }

                        this.blockMesher.putNext(applyQuadLight(
                                ((long) facingForward) |//Facing
                                (A&~LM) |
                                (lighter&LM) |//Apply lighting
                                inwardCopy |
                                sameFluidAbove,
                                Am)
                        );
                    }
                }

                this.blockMesher.endRow();
            }
            this.blockMesher.finish();
        }
    }

    private void generateYZFluidOuterGeometry(int axis) {
        this.blockMesher.doAuxiliaryFaceOffset = false;
        //Hacky generate section side faces (without check neighbor section)
        for (int side = 0; side < 2; side++) {//-, +
            int layer = side == 0 ? 0 : 31;
            this.blockMesher.auxiliaryPosition = layer;
            int cSkips = 0;
            for (int other = 0; other < 32; other++) {
                int pidx = axis == 0 ? (layer * 32 + other) : (other * 32 + layer);
                int msk = this.fluidMasks[pidx];
                if (msk == 0) {
                    cSkips += 32;
                    continue;
                }

                this.blockMesher.skip(cSkips);
                cSkips = 0;

                int cIdx = -1;
                while (msk != 0) {
                    int index = Integer.numberOfTrailingZeros(msk);//Is also the x-axis index
                    int delta = index - cIdx - 1;
                    cIdx = index; //index--;
                    if (delta != 0) this.blockMesher.skip(delta);
                    msk &= ~Integer.lowestOneBit(msk);

                    {
                        int idx = index + (pidx * 32);


                        int neighborIdx = ((axis+1)*32*32 * 2)+(side)*32*32;
                        long neighborId = this.neighboringFaces[neighborIdx + (other*32) + index];

                        long A = this.sectionData[idx * 2];
                        long Am = this.sectionData[idx * 2 + 1];

                        if (ModelQueries.containsFluid(Am)) {
                            int modelId = (int) ((A>>26)&0xFFFF);
                            A &= ~(0xFFFFL<<26);
                            int fluidId = this.modelMan.getFluidClientStateId(modelId);
                            A |= Integer.toUnsignedLong(fluidId)<<26;
                            Am = this.modelMan.getModelMetadataFromClientId(fluidId);

                            //We need to update the typing info for A
                            A &= ~0b110L; A |= getQuadTyping(Am);
                            A = this.restoreFluidBiome(A, idx);
                        }

                        //For a side face (axis 1) the block that owns the face is at x index, y other and z layer, and
                        // the block beside it at z besideZ, in the section beside this one
                        int besideZ = side == 0 ? -1 : 32;

                        //Check and test if can cull W.R.T neighbor
                        if (Mapper.getBlockId(neighborId) != 0) {//Not air
                            int modelId = this.modelMan.getModelId(Mapper.getBlockId(neighborId));
                            long meta = this.modelMan.getModelMetadataFromClientId(modelId);
                            if (ModelQueries.containsFluid(meta)) {
                                modelId = this.modelMan.getFluidClientStateId(modelId);
                            }
                            if (ModelQueries.cullsSame(Am)) {
                                if (modelId == ((A>>26)&0xFFFF) && !(axis == 1 && this.isFootFace(Am, index, other, layer, index, besideZ))) {
                                    this.blockMesher.skip(1);
                                    continue;
                                }
                            }

                            if (CHECK_NEIGHBOR_FACE_OCCLUSION) {
                                if (ModelQueries.faceOccludes(meta, (axis << 1) | (1 - side))) {
                                    this.blockMesher.skip(1);
                                    continue;
                                }
                            }
                        }

                        long inwardCopy;
                        if (axis == 0 && side == 0) {
                            inwardCopy = this.inwardCopyOfBottomFaceIntoSectionBelow(A, Am, neighborId, index, other);
                        } else {
                            inwardCopy = inwardCopyOfFace(A, Am, this.metadataOfNeighborBlock(neighborId));
                        }
                        long sameFluidAbove = axis == 1 ? this.sameFluidAboveMark(Am, index, other, layer) : 0;

                        this.blockMesher.putNext(applyQuadLight(
                                (side == 0 ? 0L : 1L) |
                                (A&~LM) |
                                this.neighborLighting(neighborId) |
                                inwardCopy |
                                sameFluidAbove,
                                Am)
                        );
                    }
                }
                this.blockMesher.endRow();
            }
            this.blockMesher.finish();
        }
        this.blockMesher.doAuxiliaryFaceOffset = true;
    }

    private void generateYZNonOpaqueInnerGeometry(int axis) {
        //Note: think is ok to just reuse.. blockMesher
        this.seondaryblockMesher.doAuxiliaryFaceOffset = false;
        this.blockMesher.axis = axis;
        this.seondaryblockMesher.axis = axis;
        for (int layer = 1; layer < 31; layer++) {//(should be 1->31, then have outer face mesher)
            this.blockMesher.auxiliaryPosition = layer;
            this.seondaryblockMesher.auxiliaryPosition = layer;
            int cSkip = 0;
            for (int other = 0; other < 32; other++) {//TODO: need to do the faces that border sections
                int pidx = axis == 0 ? (layer * 32 + other) : (other * 32 + layer);
                int skipAmount = axis==0?32*32:32;

                int msk = this.nonOpaqueMasks[pidx];

                if (msk == 0) {
                    cSkip += 32;
                    continue;
                }

                this.blockMesher.skip(cSkip);
                this.seondaryblockMesher.skip(cSkip);
                cSkip = 0;

                int cIdx = -1;
                while (msk != 0) {
                    int index = Integer.numberOfTrailingZeros(msk);//Is also the x-axis index
                    int delta = index - cIdx - 1;
                    cIdx = index; //index--;
                    if (delta != 0) {
                        this.blockMesher.skip(delta);
                        this.seondaryblockMesher.skip(delta);
                    }
                    msk &= ~Integer.lowestOneBit(msk);

                    {
                        int idx = index + (pidx * 32);

                        long A = this.sectionData[idx * 2];
                        long B = this.sectionData[idx * 2+1];

                        meshNonOpaqueFace((axis<<1)|0, A, B, this.sectionData[(idx-skipAmount)*2], this.sectionData[(idx-skipAmount)*2+1], this.seondaryblockMesher);//-
                        meshNonOpaqueFace((axis<<1)|1, A, B, this.sectionData[(idx+skipAmount)*2], this.sectionData[(idx+skipAmount)*2+1], this.blockMesher);//+
                    }
                }
                this.blockMesher.endRow();
                this.seondaryblockMesher.endRow();
            }
            this.blockMesher.finish();
            this.seondaryblockMesher.finish();
        }
    }

    private void generateYZNonOpaqueOuterGeometry(int axis) {
        //Note: think is ok to just reuse.. blockMesher
        this.seondaryblockMesher.doAuxiliaryFaceOffset = false;
        this.blockMesher.axis = axis;
        this.seondaryblockMesher.axis = axis;
        for (int side = 0; side < 2; side++) {//-, +
            int layer = side == 0 ? 0 : 31;
            int skipAmount = (axis==0?32*32:32) * (1-(side*2));
            this.blockMesher.auxiliaryPosition = layer;
            this.seondaryblockMesher.auxiliaryPosition = layer;
            int cSkips = 0;
            for (int other = 0; other < 32; other++) {
                int pidx = axis == 0 ? (layer * 32 + other) : (other * 32 + layer);
                int msk = this.nonOpaqueMasks[pidx];
                if (msk == 0) {
                    cSkips += 32;
                    continue;
                }

                this.blockMesher.skip(cSkips);
                this.seondaryblockMesher.skip(cSkips);
                cSkips = 0;

                int cIdx = -1;
                while (msk != 0) {
                    int index = Integer.numberOfTrailingZeros(msk);//Is also the x-axis index
                    int delta = index - cIdx - 1;
                    cIdx = index; //index--;
                    if (delta != 0) {
                        this.blockMesher.skip(delta);
                        this.seondaryblockMesher.skip(delta);
                    }
                    msk &= ~Integer.lowestOneBit(msk);

                    {
                        int idx = index + (pidx * 32);


                        int neighborIdx = ((axis+1)*32*32 * 2)+(side)*32*32;
                        long neighborId = this.neighboringFaces[neighborIdx + (other*32) + index];

                        long A = this.sectionData[idx * 2];
                        long Am = this.sectionData[idx * 2 + 1];

                        boolean fail = false;
                        //Check and test if can cull W.R.T neighbor
                        if (Mapper.getBlockId(neighborId) != 0) {//Not air
                            int modelId = this.modelMan.getModelId(Mapper.getBlockId(neighborId));


                            if (faceCulledBySameModel(Am, (axis<<1)|side) && modelId == ((A>>26)&0xFFFF)) {//TODO: FIXME, this technically isnt correct as need to check self occulsion, thinks?
                                //TODO: check self occlsuion in the if statment
                                fail = true;
                            } else {
                                long meta = this.modelMan.getModelMetadataFromClientId(modelId);

                                if (ModelQueries.faceOccludes(meta, (axis << 1) | (1 - side))) {
                                    fail = true;
                                }
                            }
                        }

                        long nA = this.sectionData[(idx+skipAmount) * 2];
                        long nB = this.sectionData[(idx+skipAmount) * 2 + 1];
                        boolean failB = false;
                        //TODO: check self occlusion

                        if (faceCulledBySameModel(nB, (axis<<1)|(1-side)) && (nA&(0xFFFFL<<26)) == (A&(0xFFFFL<<26))) {//TODO: FIXME, this technically isnt correct as need to check self occulsion, thinks?
                            //TODO: check self occlsuion in the if statment
                            failB = true;
                        } else {
                            if (ModelQueries.faceOccludes(nB, (axis << 1) | (side))) {
                                failB = true;
                            }
                        }


                        //Light the faces as inside the section (meshNonOpaqueFace). The block in front is neighborId across the
                        // section border, or the block at nA inside the section. Before, both faces took their own light,
                        // so a flat translucent face was darker on every section border plane, a stripe every 32 cells
                        long neighborMeta = this.metadataOfNeighborBlock(neighborId);
                        long neighborLight = neighborLighting(neighborId, neighborMeta);
                        if (ModelQueries.faceExists(Am, (axis<<1)|1) && ((side==1&&!fail) || (side==0&&!failB))) {
                            boolean selfLit = ModelQueries.faceUsesSelfLighting(Am, (axis<<1)|1);
                            this.blockMesher.putNext(applyQuadLight(
                                    (long) (false ? 0L : 1L) |
                                    (A&~LM) |
                                    faceLighting(selfLit, A, side==1?neighborLight:nA),
                                    Am,
                                    selfLit?0:(side==1?neighborMeta:nB))
                            );
                        } else {
                            this.blockMesher.skip(1);
                        }

                        if (ModelQueries.faceExists(Am, (axis<<1)|0) && ((side==0&&!fail) || (side==1&&!failB))) {
                            boolean selfLit = ModelQueries.faceUsesSelfLighting(Am, (axis<<1)|0);
                            this.seondaryblockMesher.putNext(applyQuadLight(
                                    (long) (true ? 0L : 1L) |
                                    (A&~LM) |
                                    faceLighting(selfLit, A, side==0?neighborLight:nA),
                                    Am,
                                    selfLit?0:(side==0?neighborMeta:nB))
                            );
                        } else {
                            this.seondaryblockMesher.skip(1);
                        }
                    }
                }
                this.blockMesher.endRow();
                this.seondaryblockMesher.endRow();
            }
            this.blockMesher.finish();
            this.seondaryblockMesher.finish();
        }
    }

    private void generateYZFaces() {
        for (int axis = 0; axis < 2; axis++) {//Y then Z
            this.blockMesher.axis = axis;

            this.generateYZOpaqueInnerGeometry(axis);
            this.generateYZOpaqueOuterGeometry(axis);

            this.blockMesher.fluidQuad = true;
            this.generateYZFluidInnerGeometry(axis);
            this.generateYZFluidOuterGeometry(axis);
            this.blockMesher.fluidQuad = false;
            if (CHECK_NEIGHBOR_FACE_OCCLUSION) {
                this.generateYZNonOpaqueInnerGeometry(axis);
                this.generateYZNonOpaqueOuterGeometry(axis);
            }
        }
    }


    private final Mesher[] xAxisMeshers = new Mesher[32];
    private final Mesher[] secondaryXAxisMeshers = new Mesher[32];
    {
        for (int i = 0; i < 32; i++) {
            var mesher = new Mesher();
            mesher.auxiliaryPosition = i;
            mesher.axis = 2;//X axis
            this.xAxisMeshers[i] = mesher;
        }
        if (CHECK_NEIGHBOR_FACE_OCCLUSION) {
            for (int i = 0; i < 32; i++) {
                var mesher = new Mesher();
                mesher.auxiliaryPosition = i;
                mesher.axis = 2;//X axis
                mesher.doAuxiliaryFaceOffset = false;
                this.secondaryXAxisMeshers[i] = mesher;
            }
        }
    }

    private static final long X_I_MSK = 0x4210842108421L;

    private void generateXOpaqueInnerGeometry() {
        for (int y = 0; y < 32; y++) {
            long sumA = 0;
            long sumB = 0;
            long sumC = 0;
            int partialHasCount = -1;
            int msk = 0;
            for (int z = 0; z < 32; z++) {
                int lMsk = this.opaqueMasks[y*32+z];
                msk = (lMsk^(lMsk>>>1));
                //TODO: fixme? doesnt this generate extra geometry??
                msk &= -1>>>1;//Remove top bit as we dont actually know/have the data for that slice

                //Always increment cause can do funny trick (i.e. -1 on skip amount)
                sumA += X_I_MSK;
                sumB += X_I_MSK;
                sumC += X_I_MSK;

                partialHasCount &= ~msk;

                if (z == 30 && partialHasCount != 0) {//Hackfix for incremental count overflow issue
                    int cmsk = partialHasCount;
                    while (cmsk!=0) {
                        int index = Integer.numberOfTrailingZeros(cmsk);
                        cmsk &= ~Integer.lowestOneBit(cmsk);
                        //TODO: fixme! check this is correct or if should be 30
                        this.xAxisMeshers[index].skip(31);
                    }
                    //Clear the sum
                    sumA &= ~(Long.expand(Integer.toUnsignedLong(partialHasCount), X_I_MSK)*0x1F);
                    sumB &= ~(Long.expand(Integer.toUnsignedLong(partialHasCount)>>11, X_I_MSK)*0x1F);
                    sumC &= ~(Long.expand(Integer.toUnsignedLong(partialHasCount)>>22, X_I_MSK)*0x1F);
                }

                if (msk == 0) {
                    continue;
                }

                /*
                {//Dont need this as can just increment everything then -1 in mask
                    //Compute and increment skips for indexes
                    long imsk = Integer.toUnsignedLong(~msk);// we only want to increment where there isnt a face
                    sumA += Long.expand(imsk, X_I_MSK);
                    sumB += Long.expand(imsk>>11, X_I_MSK);
                    sumC += Long.expand(imsk>>22, X_I_MSK);
                }*/

                int faceForwardMsk = msk&lMsk;
                int iter = msk;
                while (iter!=0) {
                    int index = Integer.numberOfTrailingZeros(iter);
                    iter &= ~Integer.lowestOneBit(iter);

                    var mesher = this.xAxisMeshers[index];

                    int skipCount;//Compute the skip count
                    {//TODO: Branch-less
                        //Compute skip and clear
                        if (index<11) {
                            skipCount = (int) (sumA>>(index*5));
                            sumA &= ~(0x1FL<<(index*5));
                        } else if (index<22) {
                            skipCount = (int) (sumB>>((index-11)*5));
                            sumB &= ~(0x1FL<<((index-11)*5));
                        } else {
                            skipCount = (int) (sumC>>((index-22)*5));
                            sumC &= ~(0x1FL<<((index-22)*5));
                        }
                        skipCount &= 0x1F;
                        skipCount--;
                    }

                    if (skipCount != 0) {
                        mesher.skip(skipCount);
                    }

                    int facingForward = ((faceForwardMsk>>index)&1);
                    {
                        int idx = index + (z * 32) + (y * 32 * 32);
                        //TODO: swap this out for something not getting the next entry

                        //Flip data with respect to facing direction
                        int iA = idx * 2 + (facingForward == 1 ? 0 : 2);
                        int iB = idx * 2 + (facingForward == 1 ? 2 : 0);

                        //Check if next culls this face
                        if (CHECK_NEIGHBOR_FACE_OCCLUSION) {
                            //TODO: check self occlsuion
                            if (ModelQueries.faceOccludes(this.sectionData[iB + 1], (2 << 1) | (1 - facingForward))) {
                                mesher.skip(1);
                                continue;
                            }
                        }

                        long selfModel = this.sectionData[iA];
                        long selfMeta  = this.sectionData[iA+1];
                        long nextModel = this.sectionData[iB];

                        //Example thing thats just wrong but as example
                        mesher.putNext(applyQuadLight(
                                ((long) facingForward) |//Facing
                                (selfModel&~LM) |
                                (nextModel&LM),//TODO FIX THIS (self lighting)
                                selfMeta,
                                this.sectionData[iB + 1]
                                )
                        );
                    }
                }
            }

            //Need to skip the remaining entries in the skip array
            {
                msk = ~msk;//Invert the mask as we only need to set stuff that isnt 0
                while (msk!=0) {
                    int index = Integer.numberOfTrailingZeros(msk);
                    msk &= ~Integer.lowestOneBit(msk);
                    int skipCount;
                    if (index < 11) {
                        skipCount = (int) (sumA>>(index*5));
                    } else if (index<22) {
                        skipCount = (int) (sumB>>((index-11)*5));
                    } else {
                        skipCount = (int) (sumC>>((index-22)*5));
                    }
                    skipCount &= 0x1F;

                    if (skipCount != 0) {
                        this.xAxisMeshers[index].skip(skipCount);
                    }
                }
            }
        }
    }

    private void generateXOuterOpaqueGeometry() {
        //Generate the side faces, hackily, using 0 and 31 mesher

        var ma = this.xAxisMeshers[0];
        var mb = this.xAxisMeshers[31];
        ma.finish();
        mb.finish();
        ma.doAuxiliaryFaceOffset = false;
        mb.doAuxiliaryFaceOffset = false;

        for (int y = 0; y < 32; y++) {
            int skipA = 0;
            int skipB = 0;
            for (int z = 0; z < 32; z++) {
                int i = y*32+z;
                int msk = this.opaqueMasks[i];
                if ((msk & 1) != 0) {//-x
                    long neighborId = this.neighboringFaces[i];
                    boolean oki = true;
                    long neighborMeta = 0;//Air
                    if (Mapper.getBlockId(neighborId) != 0) {//Not air
                        long meta = this.modelMan.getModelMetadataFromClientId(this.modelMan.getModelId(Mapper.getBlockId(neighborId)));
                        neighborMeta = meta;
                        if (ModelQueries.isFullyOpaque(meta)) {
                            oki = false;
                        } else if (CHECK_NEIGHBOR_FACE_OCCLUSION && ModelQueries.faceOccludes(meta, (2 << 1) | (1 - 0))) {
                            //TODO check self occlsion
                            oki = false;
                        }
                    }
                    if (oki) {
                        ma.skip(skipA); skipA = 0;
                        long A = this.sectionData[(i<<5) * 2];
                        long Am = this.sectionData[(i<<5) * 2+1];
                        ma.putNext(applyQuadLight(
                                0L |
                                (A&~LM) |
                                neighborLighting(neighborId, neighborMeta),
                                Am,
                                neighborMeta
                                )
                        );
                    } else {skipA++;}
                } else {skipA++;}

                if ((msk & (1<<31)) != 0) {//+x
                    long neighborId = this.neighboringFaces[i+32*32];
                    boolean oki = true;
                    long neighborMeta = 0;//Air
                    if (Mapper.getBlockId(neighborId) != 0) {//Not air
                        long meta = this.modelMan.getModelMetadataFromClientId(this.modelMan.getModelId(Mapper.getBlockId(neighborId)));
                        neighborMeta = meta;
                        if (ModelQueries.isFullyOpaque(meta)) {
                            oki = false;
                        } else if (CHECK_NEIGHBOR_FACE_OCCLUSION && ModelQueries.faceOccludes(meta, (2 << 1) | (1 - 1))) {
                            //TODO check self occlsion
                            oki = false;
                        }
                    }
                    if (oki) {
                        mb.skip(skipB); skipB = 0;
                        long A = this.sectionData[(i*32+31) * 2];
                        long Am = this.sectionData[(i*32+31) * 2+1];
                        mb.putNext(applyQuadLight(
                                1L |
                                (A&~LM) |
                                neighborLighting(neighborId, neighborMeta),
                                Am,
                                neighborMeta
                                )
                        );
                    } else {skipB++;}
                } else {skipB++;}
            }
            ma.skip(skipA);
            mb.skip(skipB);
        }

        ma.finish();
        mb.finish();
        ma.doAuxiliaryFaceOffset = true;
        mb.doAuxiliaryFaceOffset = true;
    }

    private void generateXInnerFluidGeometry() {
        for (int y = 0; y < 32; y++) {
            long sumA = 0;
            long sumB = 0;
            long sumC = 0;
            int partialHasCount = -1;
            int msk = 0;
            for (int z = 0; z < 32; z++) {
                int oMsk = this.opaqueMasks[y*32+z];
                int fMsk = this.fluidMasks[y*32+z];
                int lMsk = oMsk|fMsk;
                msk = (lMsk^(lMsk>>>1));
                //TODO: fixme? doesnt this generate extra geometry??
                msk &= -1>>>1;//Remove top bit as we dont actually know/have the data for that slice

                //Dont generate geometry for opaque faces
                msk &= fMsk|(fMsk>>1);

                //Faces between two fluid blocks that may be foot faces (isFootFace): one block has a fluid above and
                // the other has none. Bit i stands for the face between blocks i and i + 1, as in msk
                int footFaceMsk = 0;
                int footFacesForward = 0;
                if ((fMsk & (fMsk>>>1)) != 0) {
                    int fluidAbove = this.fluidMaskAbove(y, z);
                    int withFluidAbove = fMsk & fluidAbove;
                    int withoutFluidAbove = fMsk & ~fluidAbove;
                    footFacesForward = withFluidAbove & (withoutFluidAbove>>>1);
                    footFaceMsk = footFacesForward | (withoutFluidAbove & (withFluidAbove>>>1));
                    footFaceMsk &= -1>>>1;
                }
                //A face in msk belongs to the filled block of its two; a foot face to the block with fluid above
                int faceForwardMsk = (msk&lMsk) | footFacesForward;
                msk |= footFaceMsk;

                //Always increment cause can do funny trick (i.e. -1 on skip amount)
                sumA += X_I_MSK;
                sumB += X_I_MSK;
                sumC += X_I_MSK;

                partialHasCount &= ~msk;

                if (z == 30 && partialHasCount != 0) {//Hackfix for incremental count overflow issue
                    int cmsk = partialHasCount;
                    while (cmsk!=0) {
                        int index = Integer.numberOfTrailingZeros(cmsk);
                        cmsk &= ~Integer.lowestOneBit(cmsk);
                        //TODO: fixme! check this is correct or if should be 30
                        this.xAxisMeshers[index].skip(31);
                    }
                    //Clear the sum
                    sumA &= ~(Long.expand(Integer.toUnsignedLong(partialHasCount), X_I_MSK)*0x1F);
                    sumB &= ~(Long.expand(Integer.toUnsignedLong(partialHasCount)>>11, X_I_MSK)*0x1F);
                    sumC &= ~(Long.expand(Integer.toUnsignedLong(partialHasCount)>>22, X_I_MSK)*0x1F);
                }

                if (msk == 0) {
                    continue;
                }

                int iter = msk;
                while (iter!=0) {
                    int index = Integer.numberOfTrailingZeros(iter);
                    iter &= ~Integer.lowestOneBit(iter);

                    var mesher = this.xAxisMeshers[index];

                    int skipCount;//Compute the skip count
                    {//TODO: Branch-less
                        //Compute skip and clear
                        if (index<11) {
                            skipCount = (int) (sumA>>(index*5));
                            sumA &= ~(0x1FL<<(index*5));
                        } else if (index<22) {
                            skipCount = (int) (sumB>>((index-11)*5));
                            sumB &= ~(0x1FL<<((index-11)*5));
                        } else {
                            skipCount = (int) (sumC>>((index-22)*5));
                            sumC &= ~(0x1FL<<((index-22)*5));
                        }
                        skipCount &= 0x1F;
                        skipCount--;
                    }

                    if (skipCount != 0) {
                        mesher.skip(skipCount);
                    }

                    int facingForward = ((faceForwardMsk>>index)&1);
                    {
                        int idx = index + (z * 32) + (y * 32 * 32);

                        //The facingForward thing is to get next entry automajicly
                        int ai = (idx+(1-facingForward))*2;
                        int bi = (idx+facingForward)*2;

                        if (CHECK_NEIGHBOR_FACE_OCCLUSION) {
                            if (ModelQueries.faceOccludes(this.sectionData[bi + 1], (2 << 1) | (1 - facingForward))) {
                                //TODO check self occlsion
                                mesher.skip(1);
                                continue;
                            }
                        }

                        long A = this.sectionData[ai];
                        long Am = this.sectionData[ai+1];

                        //TODO: check if must cull against next entries face
                        if (ModelQueries.containsFluid(Am)) {
                            int modelId = (int) ((A>>26)&0xFFFF);
                            A &= ~(0xFFFFL<<26);
                            int fluidId = this.modelMan.getFluidClientStateId(modelId);
                            A |= Integer.toUnsignedLong(fluidId)<<26;
                            Am = this.modelMan.getModelMetadataFromClientId(fluidId);

                            //Update quad typing info to be the fluid type
                            A &= ~0b110L; A |= getQuadTyping(Am);
                        }

                        //The block that owns the face is at x aX, the block it looks into at x bX
                        int aX = index + (1 - facingForward);
                        int bX = index + facingForward;
                        if (((footFaceMsk >> index) & 1) != 0 && !this.isFootFace(Am, aX, y, z, bX, z)) {
                            mesher.skip(1);
                            continue;
                        }

                        long lighter = this.sectionData[bi];
                        //if (!ModelQueries.faceUsesSelfLighting(Am, facingForward|(axis*2))) {//TODO: check this is right
                        //    lighter = this.sectionData[bi];
                        //}

                        //Example thing thats just wrong but as example
                        mesher.putNext(applyQuadLight(
                                ((long) facingForward) |//Facing
                                (A&~LM) |
                                (lighter&LM) |//Lighting
                                inwardCopyOfFace(A, Am, this.sectionData[bi+1]) |
                                this.sameFluidAboveMark(Am, aX, y, z),
                                Am
                                )
                        );
                    }
                }
            }

            //Need to skip the remaining entries in the skip array
            {
                msk = ~msk;//Invert the mask as we only need to set stuff that isnt 0
                while (msk!=0) {
                    int index = Integer.numberOfTrailingZeros(msk);
                    msk &= ~Integer.lowestOneBit(msk);
                    int skipCount;
                    if (index < 11) {
                        skipCount = (int) (sumA>>(index*5));
                    } else if (index<22) {
                        skipCount = (int) (sumB>>((index-11)*5));
                    } else {
                        skipCount = (int) (sumC>>((index-22)*5));
                    }
                    skipCount &= 0x1F;

                    if (skipCount != 0) {
                        this.xAxisMeshers[index].skip(skipCount);
                    }
                }
            }
        }
    }

    private void generateXOuterFluidGeometry() {
        //Generate the side faces, hackily, using 0 and 31 mesher

        var ma = this.xAxisMeshers[0];
        var mb = this.xAxisMeshers[31];
        ma.finish();
        mb.finish();
        ma.doAuxiliaryFaceOffset = false;
        mb.doAuxiliaryFaceOffset = false;

        for (int y = 0; y < 32; y++) {
            int skipA = 0;
            int skipB = 0;
            for (int z = 0; z < 32; z++) {
                int i = y*32+z;
                int msk = this.fluidMasks[i];
                if ((msk & 1) != 0) {//-x
                    long neighborId = this.neighboringFaces[i];
                    boolean oki = true;

                    int sidx = (i<<5) * 2;
                    long A = this.sectionData[sidx];
                    long Am = this.sectionData[sidx + 1];

                    if (ModelQueries.containsFluid(Am)) {
                        int modelId = (int) ((A>>26)&0xFFFF);
                        A &= ~(0xFFFFL<<26);
                        int fluidId = this.modelMan.getFluidClientStateId(modelId);
                        A |= Integer.toUnsignedLong(fluidId)<<26;
                        Am = this.modelMan.getModelMetadataFromClientId(fluidId);

                        //Update quad typing info to be the fluid type
                        A &= ~0b110L; A |= getQuadTyping(Am);
                    }


                    if (Mapper.getBlockId(neighborId) != 0) {//Not air

                        int modelId = this.modelMan.getModelId(Mapper.getBlockId(neighborId));
                        long meta = this.modelMan.getModelMetadataFromClientId(modelId);
                        if (ModelQueries.isFullyOpaque(meta)) {
                            oki = false;
                        }

                        //Check neighbor face
                        if (CHECK_NEIGHBOR_FACE_OCCLUSION) {
                            if (ModelQueries.faceOccludes(meta, (2 << 1) | (1-0))) {
                                oki = false;
                            }
                        }

                        if (ModelQueries.containsFluid(meta)) {
                            modelId = this.modelMan.getFluidClientStateId(modelId);
                        }

                        if (ModelQueries.cullsSame(Am)) {
                            if (modelId == ((A>>26)&0xFFFF) && !this.isFootFace(Am, 0, y, z, -1, z)) {
                                oki = false;
                            }
                        }
                    }

                    if (oki) {
                        ma.skip(skipA); skipA = 0;

                        long lightData = this.neighborLighting(neighborId);

                        ma.putNext(applyQuadLight(
                                0L |
                                (A&~LM) |
                                lightData |
                                inwardCopyOfFace(A, Am, this.metadataOfNeighborBlock(neighborId)) |
                                this.sameFluidAboveMark(Am, 0, y, z),
                                Am
                                )
                        );
                    } else {skipA++;}
                } else {skipA++;}

                if ((msk & (1<<31)) != 0) {//+x
                    long neighborId = this.neighboringFaces[i+32*32];
                    boolean oki = true;


                    int sidx = (i*32+31) * 2;
                    long A = this.sectionData[sidx];
                    long Am = this.sectionData[sidx + 1];

                    //TODO: check if must cull against next entries face
                    if (ModelQueries.containsFluid(Am)) {
                        int modelId = (int) ((A>>26)&0xFFFF);
                        A &= ~(0xFFFFL<<26);
                        int fluidId = this.modelMan.getFluidClientStateId(modelId);
                        A |= Integer.toUnsignedLong(fluidId)<<26;
                        Am = this.modelMan.getModelMetadataFromClientId(fluidId);

                        //Update quad typing info to be the fluid type
                        A &= ~0b110L; A |= getQuadTyping(Am);
                    }



                    if (Mapper.getBlockId(neighborId) != 0) {//Not air
                        int modelId = this.modelMan.getModelId(Mapper.getBlockId(neighborId));
                        long meta = this.modelMan.getModelMetadataFromClientId(modelId);
                        if (ModelQueries.isFullyOpaque(meta)) {
                            oki = false;
                        }

                        //Check neighbor face
                        if (CHECK_NEIGHBOR_FACE_OCCLUSION) {
                            if (ModelQueries.faceOccludes(meta, (2 << 1) | (1-1))) {
                                oki = false;
                            }
                        }

                        if (ModelQueries.containsFluid(meta)) {
                            modelId = this.modelMan.getFluidClientStateId(modelId);
                        }

                        if (ModelQueries.cullsSame(Am)) {
                            if (modelId == ((A>>26)&0xFFFF) && !this.isFootFace(Am, 31, y, z, 32, z)) {
                                oki = false;
                            }
                        }
                    }

                    if (oki) {
                        mb.skip(skipB); skipB = 0;

                        long lightData = this.neighborLighting(neighborId);

                        mb.putNext(applyQuadLight(
                                1L |
                                (A&~LM) |
                                lightData |
                                inwardCopyOfFace(A, Am, this.metadataOfNeighborBlock(neighborId)) |
                                this.sameFluidAboveMark(Am, 31, y, z),
                                Am
                                )
                        );
                    } else {skipB++;}
                } else {skipB++;}
            }
            ma.skip(skipA);
            mb.skip(skipB);
        }

        ma.finish();
        mb.finish();
        ma.doAuxiliaryFaceOffset = true;
        mb.doAuxiliaryFaceOffset = true;
    }

    private void generateXNonOpaqueInnerGeometry() {
        for (int y = 0; y < 32; y++) {
            long sumA = 0;
            long sumB = 0;
            long sumC = 0;
            int partialHasCount = -1;
            int msk = 0;
            for (int z = 0; z < 32; z++) {
                msk = this.nonOpaqueMasks[y*32+z]&(~0x80000001);//Dont mesh the outer layer

                //Always increment cause can do funny trick (i.e. -1 on skip amount)
                sumA += X_I_MSK;
                sumB += X_I_MSK;
                sumC += X_I_MSK;

                partialHasCount &= ~msk;

                if (z == 30 && partialHasCount != 0) {//Hackfix for incremental count overflow issue
                    int cmsk = partialHasCount;
                    while (cmsk!=0) {
                        int index = Integer.numberOfTrailingZeros(cmsk);
                        cmsk &= ~Integer.lowestOneBit(cmsk);

                        this.xAxisMeshers[index].skip(31);
                        this.secondaryXAxisMeshers[index].skip(31);
                    }
                    //Clear the sum
                    sumA &= ~(Long.expand(Integer.toUnsignedLong(partialHasCount), X_I_MSK)*0x1F);
                    sumB &= ~(Long.expand(Integer.toUnsignedLong(partialHasCount)>>11, X_I_MSK)*0x1F);
                    sumC &= ~(Long.expand(Integer.toUnsignedLong(partialHasCount)>>22, X_I_MSK)*0x1F);
                }

                if (msk == 0) {
                    continue;
                }

                int iter = msk;
                while (iter!=0) {
                    int index = Integer.numberOfTrailingZeros(iter);
                    iter &= ~Integer.lowestOneBit(iter);


                    int skipCount;//Compute the skip count
                    {//TODO: Branch-less
                        //Compute skip and clear
                        if (index<11) {
                            skipCount = (int) (sumA>>(index*5));
                            sumA &= ~(0x1FL<<(index*5));
                        } else if (index<22) {
                            skipCount = (int) (sumB>>((index-11)*5));
                            sumB &= ~(0x1FL<<((index-11)*5));
                        } else {
                            skipCount = (int) (sumC>>((index-22)*5));
                            sumC &= ~(0x1FL<<((index-22)*5));
                        }
                        skipCount &= 0x1F;
                        skipCount--;
                    }

                    var mesherA = this.xAxisMeshers[index];
                    var mesherB = this.secondaryXAxisMeshers[index];
                    if (skipCount != 0) {
                        mesherA.skip(skipCount);
                        mesherB.skip(skipCount);
                    }

                    {
                        int idx = index + (z * 32) + (y * 32 * 32);

                        long A = this.sectionData[idx*2];
                        long Am = this.sectionData[idx*2+1];

                        //Check and generate the mesh for both + and - faces
                        meshNonOpaqueFace(2<<1, A, Am, this.sectionData[(idx-1)*2], this.sectionData[(idx-1)*2+1], mesherB);//-
                        meshNonOpaqueFace((2<<1)|1, A, Am, this.sectionData[(idx+1)*2], this.sectionData[(idx+1)*2+1], mesherA);//+
                    }
                }
            }

            //Need to skip the remaining entries in the skip array
            {
                msk = ~msk;//Invert the mask as we only need to set stuff that isnt 0
                while (msk!=0) {
                    int index = Integer.numberOfTrailingZeros(msk);
                    msk &= ~Integer.lowestOneBit(msk);
                    int skipCount;
                    if (index < 11) {
                        skipCount = (int) (sumA>>(index*5));
                    } else if (index<22) {
                        skipCount = (int) (sumB>>((index-11)*5));
                    } else {
                        skipCount = (int) (sumC>>((index-22)*5));
                    }
                    skipCount &= 0x1F;

                    if (skipCount != 0) {
                        this.xAxisMeshers[index].skip(skipCount);
                        this.secondaryXAxisMeshers[index].skip(skipCount);
                    }
                }
            }
        }
    }



    //neighborALighting is the light and darkening flag of the block across the section border, see neighborLighting
    private static void dualMeshNonOpaqueOuterX(int side, long quad, long meta, int neighborAId, long neighborALighting, long neighborAMeta, long neighborBQuad, long neighborBMeta, Mesher ma, Mesher mb) {
        //side == 0 if is on 0 side and 1 if on 31 side

        //TODO: Check (neighborAId!=0) && works oki
        if ((neighborAId==0 && ModelQueries.faceExists(meta, ((2<<1)|0)^side))||(neighborAId!=0&&shouldMeshNonOpaqueBlockFace(((2<<1)|0)^side, quad, meta, ((long)neighborAId)<<26, neighborAMeta))) {
            boolean selfLit = ModelQueries.faceUsesSelfLighting(meta, ((2<<1)|0)^side);
            ma.putNext(applyQuadLight(
                    ((long)side)|
                    (quad&~LM) |
                    faceLighting(selfLit, quad, neighborALighting),
                    meta,
                    selfLit?0:neighborAMeta
                    )
            );
        } else {
            ma.skip(1);
        }

        if (shouldMeshNonOpaqueBlockFace(((2<<1)|1)^side, quad, meta, neighborBQuad, neighborBMeta)) {
            boolean selfLit = ModelQueries.faceUsesSelfLighting(meta, ((2<<1)|1)^side);
            mb.putNext(applyQuadLight(
                    ((long)(side^1))|
                    (quad&~LM) |
                    faceLighting(selfLit, quad, neighborBQuad),
                    meta,
                    selfLit?0:neighborBMeta
                    )
            );
        } else {
            mb.skip(1);
        }
    }

    private void generateXNonOpaqueOuterGeometry() {
        var npx = this.xAxisMeshers[0]; npx.finish();
        var nnx = this.secondaryXAxisMeshers[0]; nnx.finish();
        var ppx = this.xAxisMeshers[31]; ppx.finish();
        var pnx = this.secondaryXAxisMeshers[31]; pnx.finish();

        for (int y = 0; y < 32; y++) {
            int skipA = 0;
            int skipB = 0;
            for (int z = 0; z < 32; z++) {
                int i = y*32+z;
                int msk = this.nonOpaqueMasks[i];
                if ((msk & 1) != 0) {//-x
                    long neighborId = this.neighboringFaces[i];
                    //TODO also check self occlusion

                    int sidx = (i<<5) * 2;
                    long A = this.sectionData[sidx];
                    long Am = this.sectionData[sidx + 1];

                    int modelId = 0;
                    long nM = 0;
                    if (Mapper.getBlockId(neighborId) != 0) {//Not air
                        modelId = this.modelMan.getModelId(Mapper.getBlockId(neighborId));
                        nM = this.modelMan.getModelMetadataFromClientId(modelId);
                    }

                    nnx.skip(skipA);
                    npx.skip(skipA); skipA = 0;

                    dualMeshNonOpaqueOuterX(0, A, Am, modelId, neighborLighting(neighborId, nM), nM, this.sectionData[sidx+2], this.sectionData[sidx+3], nnx, npx);
                } else {skipA++;}

                if ((msk & (1<<31)) != 0) {//+x
                    long neighborId = this.neighboringFaces[i+32*32];
                    //TODO also check self occlusion


                    int sidx = (i*32+31) * 2;
                    long A = this.sectionData[sidx];
                    long Am = this.sectionData[sidx + 1];

                    int modelId = 0;
                    long nM = 0;
                    if (Mapper.getBlockId(neighborId) != 0) {//Not air
                        modelId = this.modelMan.getModelId(Mapper.getBlockId(neighborId));
                        nM = this.modelMan.getModelMetadataFromClientId(modelId);
                    }

                    pnx.skip(skipB);
                    ppx.skip(skipB); skipB = 0;

                    dualMeshNonOpaqueOuterX(1, A, Am, modelId, neighborLighting(neighborId, nM), nM, this.sectionData[sidx-2], this.sectionData[sidx-1], ppx, pnx);
                } else {skipB++;}
            }
            nnx.skip(skipA);
            npx.skip(skipA);
            pnx.skip(skipB);
            ppx.skip(skipB);
        }
    }

    private void generateXFaces() {
        this.generateXOpaqueInnerGeometry();
        this.generateXOuterOpaqueGeometry();

        for (var mesher : this.xAxisMeshers) {
            mesher.finish();
        }

        for (var mesher : this.xAxisMeshers) {
            mesher.fluidQuad = true;
        }
        this.generateXInnerFluidGeometry();
        this.generateXOuterFluidGeometry();
        for (var mesher : this.xAxisMeshers) {
            mesher.fluidQuad = false;
        }

        for (var mesher : this.xAxisMeshers) {
            mesher.finish();
        }
        if (CHECK_NEIGHBOR_FACE_OCCLUSION) {
            this.generateXNonOpaqueInnerGeometry();
            this.generateXNonOpaqueOuterGeometry();

            for (var mesher : this.xAxisMeshers) {
                mesher.finish();
            }
            for (var mesher : this.secondaryXAxisMeshers) {
                mesher.finish();
            }
        }
    }

    //Loaded chunks leave the holes of leaves see-through and draw the faces behind them, while Voxy draws leaves as opaque
    // blocks and culls every face that touches one. Where the loaded area ends, a ray through the holes of the last loaded
    // leaves finds no face on Voxy's side and shows the sky or the far ground, a dotted light line along the border.
    // The loaded area ends on planes at multiples of 16 blocks in x, y and z, so on those planes the faces of opaque blocks
    // that look into a block with holes are kept. Away from the border they lie inside Voxy's opaque blocks and stay hidden.
    // From level 4 up every voxel plane is such a plane, and keeping the faces would mesh every face inside a forest
    private void generateOpaqueFacesBehindHoles(int lvl, long[] rawSectionData) {
        if (lvl > 3) {
            return;
        }
        boolean sectionHasHoles = false;
        for (int holes : this.holeMasks) {
            sectionHasHoles |= holes != 0;
        }
        int planeSpacing = 16>>lvl;
        var mesher = this.behindHolesMesher;
        for (int axis = 0; axis < 3; axis++) {
            mesher.axis = axis;
            for (int plane = 0; plane <= 32; plane += planeSpacing) {
                boolean frontInNeighborSection = plane == 0 || plane == 32;
                if (!(frontInNeighborSection || sectionHasHoles)) {
                    continue;
                }
                mesher.auxiliaryPosition = plane - 1;
                for (int facing = 0; facing < 2; facing++) {//1: the face of the block below the plane, pointing toward +
                    int selfLayer = facing == 1 ? plane - 1 : plane;
                    int frontLayer = facing == 1 ? plane : plane - 1;
                    if (selfLayer < 0 || selfLayer > 31) {
                        continue;
                    }
                    int skips = 0;
                    for (int row = 0; row < 32; row++) {
                        int faces = this.opaqueFacesBehindHolesInRow(axis, selfLayer, frontLayer, row);
                        if (faces == 0) {
                            skips += 32;
                            continue;
                        }
                        mesher.skip(skips);
                        skips = 0;
                        for (int column = 0; column < 32; column++) {
                            if ((faces & (1 << column)) == 0) {
                                mesher.skip(1);
                                continue;
                            }
                            int self = cellIndex(axis, selfLayer, row, column);
                            long frontVoxel = this.frontVoxel(axis, frontLayer, row, column, rawSectionData);
                            //With smooth lighting, loaded chunks darken this face by the shade brightness of the leaf in
                            // front, 0.2. Voxy counts the leaf as fully opaque, so it has no darkening flag of its own
                            // (ModelQueries._darkensAdjacentFaces); its own shade brightness gives the flag here
                            long frontMeta = this.metadataOfNeighborBlock(frontVoxel);
                            mesher.putNext(applyQuadLight(
                                    ((long) facing) |
                                    (this.sectionData[self * 2] & ~LM) |
                                    ((frontVoxel&(0xFFL<<56))>>>1) |//Light of the block in front
                                    (ModelQueries._hasShadeBrightnessBelowOne(frontMeta)<<63),
                                    this.sectionData[self * 2 + 1]
                            ));
                        }
                    }
                    mesher.finish();
                }
            }
        }
    }

    //Bit per column: the block at selfLayer is opaque and the block at frontLayer is opaque with holes.
    // Rows and columns follow the order the meshers take the faces of the axis in
    private int opaqueFacesBehindHolesInRow(int axis, int selfLayer, int frontLayer, int row) {
        int faces = 0;
        if (axis == 0) {
            faces = this.opaqueMasks[selfLayer * 32 + row];
        } else if (axis == 1) {
            faces = this.opaqueMasks[row * 32 + selfLayer];
        } else {
            for (int column = 0; column < 32; column++) {
                faces |= ((this.opaqueMasks[row * 32 + column] >>> selfLayer) & 1) << column;
            }
        }
        if (faces == 0) {
            return 0;
        }
        if (frontLayer < 0 || frontLayer > 31) {
            int remaining = faces;
            while (remaining != 0) {
                int column = Integer.numberOfTrailingZeros(remaining);
                remaining &= ~Integer.lowestOneBit(remaining);
                int frontBlockId = Mapper.getBlockId(this.neighboringFaces[neighborFaceIndex(axis, frontLayer, row, column)]);
                int frontModelId = frontBlockId == 0 ? 0 : this.modelMan.getModelId(frontBlockId);
                //Model 0 counts as air, as in prepareSectionData
                long frontMeta = frontModelId == 0 ? 0 : this.modelMan.getModelMetadataFromClientId(frontModelId);
                if (!(ModelQueries.isFullyOpaque(frontMeta) && ModelQueries.hasHolesDrawnOpaque(frontMeta))) {
                    faces &= ~(1 << column);
                }
            }
            return faces;
        }
        if (axis == 0) {
            return faces & this.holeMasks[frontLayer * 32 + row] & this.opaqueMasks[frontLayer * 32 + row];
        } else if (axis == 1) {
            return faces & this.holeMasks[row * 32 + frontLayer] & this.opaqueMasks[row * 32 + frontLayer];
        }
        int fronts = 0;
        for (int column = 0; column < 32; column++) {
            fronts |= (((this.holeMasks[row * 32 + column] & this.opaqueMasks[row * 32 + column]) >>> frontLayer) & 1) << column;
        }
        return faces & fronts;
    }

    //The raw voxel (block, light and biome) in front of a face, inside this section or in the neighbouring one
    private long frontVoxel(int axis, int frontLayer, int row, int column, long[] rawSectionData) {
        if (frontLayer < 0 || frontLayer > 31) {
            return this.neighboringFaces[neighborFaceIndex(axis, frontLayer, row, column)];
        }
        return rawSectionData[cellIndex(axis, frontLayer, row, column)];
    }

    //Index of a voxel (x + z*32 + y*32*32) from its layer along the axis and its row and column in the axis' meshers
    private static int cellIndex(int axis, int layer, int row, int column) {
        if (axis == 0) {//Y: rows are z, columns x
            return column + row * 32 + layer * 32 * 32;
        } else if (axis == 1) {//Z: rows are y, columns x
            return column + layer * 32 + row * 32 * 32;
        }
        return layer + column * 32 + row * 32 * 32;//X: rows are y, columns z
    }

    //Index into neighboringFaces of the voxel just outside the section, see acquireNeighborData
    private static int neighborFaceIndex(int axis, int frontLayer, int row, int column) {
        int sideBase = (axis == 2 ? 0 : (axis + 1) * 32 * 32 * 2) + (frontLayer > 31 ? 32 * 32 : 0);
        return sideBase + row * 32 + column;
    }

    private final int occupancyBarrier(int index) {
        int occ = 0;
        int msk = this.opaqueMasks[index];
        //x
        occ |= msk^(msk>>1);
        occ |= msk^(msk<<1);
        //y
        occ |= index<32*31?msk^this.opaqueMasks[index+32]:0;
        occ |= 31<index   ?msk^this.opaqueMasks[index-32]:0;
        //z
        occ |= (index&31)<31?msk^this.opaqueMasks[index+1]:0;
        occ |= 0< (index&31)?msk^this.opaqueMasks[index-1]:0;
        return occ;
    }

    //Build the occupancy set (used for AO) from the set of fully opaque blocks (atm, this can change in the future if needed to a special occupancy bitset)
    private final void buildOccupancy() {
        //We basicly want to record all the points where we go from air to solid or solid to air (this is to just get better compression)
        for (int i = 0; i < 32*32; i++) {
            int occ = this.occupancyBarrier(i);
            //We now have our occlusion mask, fill in our occupancy set
            for (;occ!=0;occ&=~Integer.lowestOneBit(occ)) {
                this.occupancy.set(i*32+Integer.numberOfTrailingZeros(occ));
            }
        }
    }

    private final void buildOccupancy16() {
        //We basicly want to record all the points where we go from air to solid or solid to air (this is to just get better compression)
        for (int i = 0; i < 16*16; i++) {
            int x = (i&15)*2;
            int y = (i>>4)*2;
            int A = this.occupancyBarrier(y*32+x); A = (A|(A>>16))&0xFFFF;
            int B = this.occupancyBarrier(y*32+x+1); B = (B|(B>>16))&0xFFFF;
            int C = this.occupancyBarrier((y+1)*32+x); C = (C|(C>>16))&0xFFFF;
            int D = this.occupancyBarrier((y+1)*32+x+1); D = (D|(D>>16))&0xFFFF;
            int occ = A|B|C|D;

            //Shink to 16 bit
            //We now have our occlusion mask, fill in our occupancy set
            for (;occ!=0;occ&=~Integer.lowestOneBit(occ)) {
                this.occupancy.set(i*16+Integer.numberOfTrailingZeros(occ));
            }
        }
    }

    private static int[] parseDebugBox(String box) {
        if (box == null) {
            return null;
        }
        String[] corners = box.split(",");
        return new int[]{Integer.parseInt(corners[0].trim()), Integer.parseInt(corners[1].trim()),
                Integer.parseInt(corners[2].trim()), Integer.parseInt(corners[3].trim())};
    }

    //One line for a section that overlaps the -Dvoxy.debugBlockQuads box: its level and position, the quads of each
    // bucket (translucent, double sided, then one per face; the translucent count includes the inward copies) and the
    // quads of each kind of block. A model shared by several blocks is listed under the first of them.
    private void logQuadsPerBlock(WorldSection section) {
        int size = 32<<section.lvl;
        int minX = WorldEngine.getX(section.key)*size;
        int minZ = WorldEngine.getZ(section.key)*size;
        int[] box = DEBUG_BLOCK_QUADS_BOX;
        if (minX > box[2] || minX+size-1 < box[0] || minZ > box[3] || minZ+size-1 < box[1]) {
            return;
        }
        if (DEBUG_BLOCK_QUADS_LINES.getAndIncrement() >= DEBUG_BLOCK_QUADS_LINE_LIMIT) {
            return;
        }
        var quadsPerBlock = new java.util.TreeMap<String, Integer>();
        int[] modelIdOfBlockId = this.modelMan._unsafeRawAccess();
        for (var entry : this.quadsPerModel.int2IntEntrySet()) {
            String block = "model" + entry.getIntKey();
            for (int blockId = 0; blockId < modelIdOfBlockId.length; blockId++) {
                if (modelIdOfBlockId[blockId] == entry.getIntKey()) {
                    var state = this.world.getMapper().getBlockStateFromBlockId(blockId);
                    block = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath();
                    break;
                }
            }
            quadsPerBlock.merge(block, entry.getIntValue(), Integer::sum);
        }
        Logger.info("Voxy block quads: lvl=" + section.lvl + " pos=" + WorldEngine.pprintPos(section.key)
                + " blocks x " + minX + ".." + (minX+size-1) + " z " + minZ + ".." + (minZ+size-1)
                + " buckets=" + Arrays.toString(this.quadCounters) + " perBlock=" + quadsPerBlock);
    }

    //section is already acquired and gets released by the parent
    public BuiltSection generateMesh(WorldSection section) {
        return generateMesh(section, section.lvl == 0);
    }

    private BuiltSection generateMesh(WorldSection section, boolean keepLeafLayers) {
        //TODO: FIXME: because of the exceptions that are thrown when aquiring modelId
        // this can result in the state of all block meshes and well _everything_ from being incorrect
        //THE EXCEPTION THAT THIS THROWS CAUSES MAJOR ISSUES

        //Copy section data to end of array so that can mutate array while reading safely
        //section.copyDataTo(this.sectionData, 32*32*32);

        //We must reset _everything_ that could have changed as we dont exactly know the state due to how the model id exception
        // throwing system works
        this.quadCount = 0;
        this.cornerSkyRecords.clear();

        {//Reset all the block meshes
            this.blockMesher.reset();
            this.blockMesher.fluidQuad = false;
            this.blockMesher.doAuxiliaryFaceOffset = true;
            this.seondaryblockMesher.reset();
            this.seondaryblockMesher.doAuxiliaryFaceOffset = true;
            this.behindHolesMesher.reset();
            for (var mesher : this.xAxisMeshers) {
                mesher.reset();
                mesher.fluidQuad = false;
                mesher.doAuxiliaryFaceOffset = true;
            }
            if (CHECK_NEIGHBOR_FACE_OCCLUSION) {
                for (var mesher : this.secondaryXAxisMeshers) {
                    mesher.reset();
                    mesher.doAuxiliaryFaceOffset = false;
                }
            }
        }
        if (this.occupancy != null) {
            this.occupancy.reset();
        }

        this.minX = Integer.MAX_VALUE;
        this.minY = Integer.MAX_VALUE;
        this.minZ = Integer.MAX_VALUE;
        this.maxX = Integer.MIN_VALUE;
        this.maxY = Integer.MIN_VALUE;
        this.maxZ = Integer.MIN_VALUE;
        this.fMinX = this.fMinY = this.fMinZ = Integer.MAX_VALUE;
        this.fMaxX = this.fMaxY = this.fMaxZ = Integer.MIN_VALUE;
        this.oMinX = this.oMinY = this.oMinZ = Integer.MAX_VALUE;
        this.oMaxX = this.oMaxY = this.oMaxZ = Integer.MIN_VALUE;

        Arrays.fill(this.quadCounters,0);
        if (this.quadsPerModel != null) {
            this.quadsPerModel.clear();
        }
        Arrays.fill(this.opaqueMasks, 0);
        Arrays.fill(this.nonOpaqueMasks, 0);
        Arrays.fill(this.fluidMasks, 0);
        Arrays.fill(this.holeMasks, 0);
        this.fluidMasksOfSectionAboveRead = false;
        this.currentLvl = section.lvl;
        this.fluidQuadsThisSection = 0;

        //Prepare everything
        // Only Vulkan bakes cutout leaves. Keep the original shading for Iris and the overflow fallback.
        this.shadeCorners = keepLeafLayers && !IrisUtil.IRIS_INSTALLED && VoxyGraphicsBackend.usesNativeVulkanRenderer();
        int neighborMskAndFlags = this.prepareSectionData(section._unsafeGetRawDataArray(), keepLeafLayers);
        if ((neighborMskAndFlags&(1<<31))!=0) {//We failed to get everything so throw exception
            throw new IdNotYetComputedException(neighborMskAndFlags&((1<<20)-1), true);
        }
        int neighborMsk = neighborMskAndFlags&0b11_11_11;
        int flags = neighborMskAndFlags>>>6;
        if (CHECK_NEIGHBOR_FACE_OCCLUSION) {
            this.acquireNeighborData(section, neighborMsk);
        }

        if (this.waterBlend != null) this.waterBlend.begin(section);
        try {
            this.generateYZFaces();
            this.generateXFaces();
            if (CHECK_NEIGHBOR_FACE_OCCLUSION) {
                this.generateOpaqueFacesBehindHoles(section.lvl, section._unsafeGetRawDataArray());
            }
        } catch (IdNotYetComputedException e) {
            e.auxBitMsk = neighborMsk;
            e.auxData = this.neighboringFaces;
            throw e;
        } finally {
            if (this.waterBlend != null) this.waterBlend.releaseNeighbours();
        }

        // A dense canopy can exhaust the index buffer for one direction.
        // Prefer a complete outer shell over dropping unrelated visible faces.
        if (keepLeafLayers) {
            for (int bucket = 1; bucket < this.quadCounters.length; bucket++) {
                if (this.quadCounters[bucket] > SharedIndexBuffer.MAX_QUADS_PER_DRAW) {
                    return generateMesh(section, false);
                }
            }
        }

        VoxyDebugFluidStats.section(section.lvl, this.fluidQuadsThisSection != 0);
        VoxyDebugFluidStats.histo(section.lvl, section.x, section.z, this.fluidQuadsThisSection != 0);
        if (VoxyDebugFluidStats.enabled() && section.lvl >= 1 && this.fluidQuadsThisSection != 0
                && this.oMaxX != Integer.MIN_VALUE && BOX_LOGS.getAndIncrement() < 3) {
            //World boxes: the section origin plus the local box times the cell size.
            int scale = 1 << section.lvl;
            int ox = section.x << (5 + section.lvl);
            int oy = section.y << (5 + section.lvl);
            int oz = section.z << (5 + section.lvl);
            Logger.info("Voxy box: lvl=" + section.lvl + " sec=" + WorldEngine.pprintPos(section.key)
                    + " waterQuads=" + this.fluidQuadsThisSection
                    + " waterX=" + (ox + this.fMinX * scale) + ".." + (ox + this.fMaxX * scale)
                    + " waterY=" + (oy + this.fMinY * scale) + ".." + (oy + this.fMaxY * scale)
                    + " waterZ=" + (oz + this.fMinZ * scale) + ".." + (oz + this.fMaxZ * scale)
                    + " groundX=" + (ox + this.oMinX * scale) + ".." + (ox + this.oMaxX * scale)
                    + " groundY=" + (oy + this.oMinY * scale) + ".." + (oy + this.oMaxY * scale)
                    + " groundZ=" + (oz + this.oMinZ * scale) + ".." + (oz + this.oMaxZ * scale));
        }
        if (VoxyDebugFluidStats.enabled()) {
            //Count the raw voxels on the sea row (y=63) of this section, once per level.
            int scale = 1 << section.lvl;
            int baseY = section.y << (5 + section.lvl);
            int local = (63 - baseY) / scale;
            if (local >= 0 && local < 32) {
                var raw = section._unsafeGetRawDataArray();
                int water = 0, air = 0, solid = 0;
                long sample = 0;
                for (int z = 0; z < 32; z++) {
                    for (int x = 0; x < 32; x++) {
                        long block = raw[(local << 10) | (z << 5) | x];
                        if (Mapper.isAir(block)) {
                            air++;
                        } else if (this.world.getMapper().isFluidBlock(block)) {
                            water++;
                            sample = Mapper.getBlockId(block);
                        } else {
                            solid++;
                        }
                    }
                }
                VoxyDebugFluidStats.seaRow(section.lvl, water, air, solid, sample);
            }
        }

        //We only care if we have quads
        if (this.occupancy != null && section.lvl == 0 /*only generate occupancy for lowest lod level*/ && this.quadCount != 0 && (flags&1) != 0) {
            this.buildOccupancy();
        }

        //-Dvoxy.debugQuadCounts=true: the two counts the translucent gate in cmdgen reads,
        //for sections that carry fluid. One line per section, capped.
        if (DEBUG_QUAD_COUNTS && (this.quadCounters[0] != 0 || this.quadCounters[1] != 0)
                && DEBUG_QUAD_LINES.getAndIncrement() < 40) {
            Logger.info("Voxy quadcounts: lvl=" + section.lvl + " pos=" + WorldEngine.pprintPos(section.key)
                    + " translucent(counts.x&0xFFFF)=" + this.quadCounters[0]
                    + " doubleSided(counts.x>>16)=" + this.quadCounters[1]
                    + " total=" + this.quadCount);
        }

        if (Boolean.getBoolean("voxy.debugFluid") && this.quadCounters[0] != 0 && DEBUG_FLUID_SECTIONS.getAndIncrement() < 6) {
            Logger.info("Voxy fluid mesh: section " + WorldEngine.pprintPos(section.key) + " translucent="
                    + this.quadCounters[0] + " doubleSided=" + this.quadCounters[1] + " faces="
                    + (this.quadCount - this.quadCounters[0] - this.quadCounters[1]) + " total=" + this.quadCount);
        }

        //TODO:NOTE! when doing face culling of translucent blocks,
        // if the connecting type of the translucent block is the same AND the face is full, discard it
        // this stops e.g. multiple layers of glass (and ocean) from having 3000 layers of quads etc
        if (this.quadCount == 0) {
            return BuiltSection.emptyWithChildren(section.key, section.getNonEmptyChildren());
        }

        if (this.quadCount >= 1<<16) {
            Logger.warn("Large quad count for section " + WorldEngine.pprintPos(section.key) + " is " + this.quadCount);
        }

        if (this.minX<0 || this.minY<0 || this.minZ<0 || 32<this.maxX || 32<this.maxY || 32<this.maxZ) {
            throw new IllegalStateException();
        }

        int keptQuadCount = this.limitBucketsToOneDraw(section.key);
        int translucentCount = this.quadCounters[0];
        int inwardCopyCount = this.inwardCopiesThatFit(section.key, translucentCount);
        this.quadCounters[0] = translucentCount + inwardCopyCount;
        keptQuadCount += inwardCopyCount;
        if (this.quadsPerModel != null) {
            this.logQuadsPerBlock(section);
        }

        int[] offsets = new int[8];
        int skySize = this.cornerSkyRecords.size();
        int waterSize = this.waterBlend == null ? 0 : this.waterBlend.prefixSize();
        int prefixSize = skySize + waterSize;
        var buff = new MemoryBuffer((prefixSize + keptQuadCount) * 8L);
        long ptr = buff.address;
        for (int i = 0; i < skySize; i++) {
            MemoryUtil.memPutLong(ptr + i * 8L, this.cornerSkyRecords.getLong(i));
        }
        // Keep the water prefix next to the translucent bucket so sorting uses the same offsets.
        if (waterSize > 0) this.waterBlend.writePrefix(ptr + skySize * 8L);
        int coff = prefixSize;
        for (int buffer = 0; buffer < 8; buffer++) {// translucent, double sided quads, 6 faces
            offsets[buffer] = coff;
            int size = this.quadCounters[buffer];
            if (buffer == 0) {
                this.copyTranslucentQuadsFarToNear(this.quadBufferPtr, ptr + coff*8L, translucentCount, inwardCopyCount != 0);
            } else {
                long source = this.quadBufferPtr + (buffer*(8*(1<<16)));
                if (skySize == 0) {
                    UnsafeUtil.memcpy(source, ptr + coff*8L, size*8L);
                } else {
                    this.copyOpaqueQuads(source, ptr, coff, size);
                }
            }
            coff += size;
        }



        int aabb = 0;
        aabb |= this.minX;
        aabb |= this.minY<<5;
        aabb |= this.minZ<<10;
        //Feel like a clown for missing the Math.max
        aabb |= Math.max(0,this.maxX-this.minX-1)<<15;
        aabb |= Math.max(0,this.maxY-this.minY-1)<<20;
        aabb |= Math.max(0,this.maxZ-this.minZ-1)<<25;

        //if (this.maxX<=this.minX||this.maxY<=this.minY||this.maxZ<=this.minZ) {
        //    throw new IllegalStateException("AABB bounds are not valid");
        //}

        MemoryBuffer occupancy = null;
        if (this.occupancy != null && !this.occupancy.isEmpty()) {
            occupancy = new MemoryBuffer(this.occupancy.writeSize());
            this.occupancy.write(occupancy.address, false);
        }

        return new BuiltSection(section.key, section.getNonEmptyChildren(), aabb, buff, offsets, occupancy,
                this.fluidQuadsThisSection > 0);
    }

    private void copyOpaqueQuads(long source, long destination, int first, int size) {
        for (int i = 0; i < size; i++) {
            long quad = MemoryUtil.memGetLong(source + i * 8L);
            if ((quad & SKY_RECORD_MASK) == SKY_RECORD_MASK) {
                int record = (int) quad;
                if (record < 0 || record >= this.cornerSkyRecords.size()) {
                    throw new IllegalStateException("Invalid corner sky record " + record);
                }
                // Records precede every draw bucket. Distances count 64-bit entries.
                quad = (quad & 0xFFFFFFFF00000000L) | (first + i - record);
            }
            MemoryUtil.memPutLong(destination + (first + i) * 8L, quad);
        }
    }

    private static final java.util.concurrent.atomic.AtomicBoolean LOGGED_QUADS_PAST_DRAW_LIMIT = new java.util.concurrent.atomic.AtomicBoolean();

    //Leaves out the quads of each bucket past SharedIndexBuffer.MAX_QUADS_PER_DRAW and returns how many quads are kept.
    // The shared index buffer holds the index pattern of that many quads (SharedIndexBuffer, and the copy VkTerrainRenderer
    // uploads). cmdgen.comp and buildtranslucents.comp draw each bucket of a section in one draw and do not clamp the count,
    // so the quads of a larger bucket past that point would read indices that the pattern does not cover.
    // The faces generateOpaqueFacesBehindHoles adds are meshed last, so they sit at the end of their buckets and are left
    // out first
    private int limitBucketsToOneDraw(long sectionKey) {
        int keptQuadCount = 0;
        for (int buffer = 0; buffer < 8; buffer++) {
            if (this.quadCounters[buffer] > SharedIndexBuffer.MAX_QUADS_PER_DRAW) {
                if (VERIFY_MESHING) {
                    throw new IllegalStateException("Section " + WorldEngine.pprintPos(sectionKey) + " has "
                            + this.quadCounters[buffer] + " quads in bucket " + buffer
                            + ", exceeding the draw limit of " + SharedIndexBuffer.MAX_QUADS_PER_DRAW);
                }
                if (LOGGED_QUADS_PAST_DRAW_LIMIT.compareAndSet(false, true)) {
                    Logger.warn("Section " + WorldEngine.pprintPos(sectionKey) + " has " + this.quadCounters[buffer]
                            + " quads in quad bucket " + buffer + ", more than the " + SharedIndexBuffer.MAX_QUADS_PER_DRAW
                            + " one draw holds, so the rest are left out. Further sections like this are not logged.");
                }
                this.quadCounters[buffer] = SharedIndexBuffer.MAX_QUADS_PER_DRAW;
            }
            keptQuadCount += this.quadCounters[buffer];
        }
        return keptQuadCount;
    }

    private static final java.util.concurrent.atomic.AtomicBoolean LOGGED_INWARD_COPIES_LEFT_OUT = new java.util.concurrent.atomic.AtomicBoolean();

    //How many inward copies the translucent bucket gets: one per quad marked NEEDS_INWARD_COPY, or none if the copies
    // would take the bucket past what one draw holds (see limitBucketsToOneDraw). Leaving out all copies of a section
    // keeps its faces whole, seen from the front
    private int inwardCopiesThatFit(long sectionKey, int translucentCount) {
        int copies = 0;
        for (int i = 0; i < translucentCount; i++) {
            copies += (MemoryUtil.memGetLong(this.quadBufferPtr + i*8L)&NEEDS_INWARD_COPY) != 0?1:0;
        }
        if (translucentCount + copies > SharedIndexBuffer.MAX_QUADS_PER_DRAW) {
            if (LOGGED_INWARD_COPIES_LEFT_OUT.compareAndSet(false, true)) {
                Logger.warn("Section " + WorldEngine.pprintPos(sectionKey) + " has more translucent quads than one draw holds"
                        + " once the inward copies of its fluid faces are added, so the copies are left out."
                        + " Further sections like this are not logged.");
            }
            return 0;
        }
        return copies;
    }

    //Translucent quads are blended in buffer order, so where two of them cover the same pixel the one drawn second ends
    // up in front. A farther face fails the depth test if a shader pack writes depth during blending
    // or Vulkan runs with -Dvoxy.translucentDepthPass=false. The shader drops faces seen from behind and keeps an inward copy only
    // when seen from behind, so every quad is seen from one side only: a face that points to +axis from the +axis side,
    // where the lower planes are the farther ones, and the reverse for -axis. An inward copy points the other way to its
    // source face.
    // Ordering each direction by layer, then by the face plane's position inside the cell, draws parallel faces far to
    // near from any view.
    // The directions are drawn Z, then X, then Y. A top or bottom face is in front of every side face that ends at or
    // before its plane, which covers ice surfaces, the walls under them and walls of one height, from above and from
    // below. A side face that rises above a top or bottom face behind it, as a glass wall standing on an ice sheet seen
    // from the side, is still drawn first. Where the two overlap, the face behind it then blends over it in the default
    // renderers and fails the depth test where depth writes stay on.
    // Sections are ordered far to near on the GPU (buildtranslucents.comp), so this order holds within one section.
    // Vulkan draws fluid quads and the other translucent quads in separate colour passes: the other quads behind the
    // nearest water, then that water, then the other quads in front of it (VkTerrainRenderer.renderTranslucent). Each
    // pass keeps this order, so it matters within each kind only.
    private static final int PLANE_STEPS_PER_BLOCK = 8;
    private static final int[] DRAW_POSITION_OF_DIRECTION = {4, 5, 0, 1, 2, 3};
    private final int[] translucentKeyOffsets = new int[6*32*PLANE_STEPS_PER_BLOCK];

    //Stable counting sort of count translucent quads, from src to dst, far to near (see translucentDrawKey).
    // NEEDS_INWARD_COPY is cleared on every quad written. With writeInwardCopies, every quad that carried it is written
    // twice, the second time as its inward copy
    private void copyTranslucentQuadsFarToNear(long src, long dst, int count, boolean writeInwardCopies) {
        var offsets = this.translucentKeyOffsets;
        Arrays.fill(offsets, 0);
        for (int i = 0; i < count; i++) {
            long quad = MemoryUtil.memGetLong(src + i*8L);
            offsets[this.translucentDrawKey(quad, false)]++;
            if (writeInwardCopies && (quad&NEEDS_INWARD_COPY) != 0) {
                offsets[this.translucentDrawKey(quad, true)]++;
            }
        }
        int start = 0;
        for (int key = 0; key < offsets.length; key++) {
            int keyCount = offsets[key];
            offsets[key] = start;
            start += keyCount;
        }
        for (int i = 0; i < count; i++) {
            long quad = MemoryUtil.memGetLong(src + i*8L);
            long drawnQuad = quad&~NEEDS_INWARD_COPY;
            int forward = offsets[this.translucentDrawKey(quad, false)]++;
            MemoryUtil.memPutLong(dst + forward * 8L, this.waterBlend == null ? drawnQuad
                    : this.waterBlend.sortedQuad(i, forward, drawnQuad));
            if (writeInwardCopies && (quad&NEEDS_INWARD_COPY) != 0) {
                int inward = offsets[this.translucentDrawKey(quad, true)]++;
                long copy = this.waterBlend == null ? drawnQuad : this.waterBlend.sortedQuad(i, inward, drawnQuad);
                MemoryUtil.memPutLong(dst + inward * 8L, copy | IS_INWARD_COPY);
            }
        }
    }

    //The plane step counts the face plane's position from the cell's lower side, so an inward copy, which lies on the
    // same plane as its source face, takes the same step and only the reverse direction
    private int translucentDrawKey(long quad, boolean asInwardCopy) {
        int face = (int) (quad&7);
        int axis = face>>1;
        int shiftAmount = axis==0?16:(axis==1?11:21);
        int layer = (int) ((quad>>>shiftAmount)&31);
        int modelId = (int) ((quad>>>26)&0xFFFF);
        int depth = this.drawnFaceDepth(modelId, face);
        int planeStep = (face&1)!=0?Math.min(PLANE_STEPS_PER_BLOCK-1, (64-depth)/(64/PLANE_STEPS_PER_BLOCK)):depth/(64/PLANE_STEPS_PER_BLOCK);
        int direction = asInwardCopy?face^1:face;
        int keysPerDirection = 32*PLANE_STEPS_PER_BLOCK;
        int directionStart = DRAW_POSITION_OF_DIRECTION[direction]*keysPerDirection;
        if ((direction&1)!=0) {
            return directionStart + layer*PLANE_STEPS_PER_BLOCK + planeStep;
        } else {
            return directionStart + (31-layer)*PLANE_STEPS_PER_BLOCK + (PLANE_STEPS_PER_BLOCK-1-planeStep);
        }
    }

    //How far the face plane the shader draws lies inside its cell, from the face's own side, in 64ths of a cell.
    // A fluid quad ignores the model's face indentation and sits on the cell boundary (setupQuad in quad_util.glsl),
    // except its top face, which getQuadCornerPos drops to the vanilla surface height
    private int drawnFaceDepth(int modelId, int face) {
        if (!ModelQueries.isFluid(this.modelMan.getModelMetadataFromClientId(modelId))) {
            return this.modelMan.getFaceDepth(modelId, face);
        }
        boolean isTopFace = face == 1;
        return isTopFace ? fluidSurfaceDepth(this.currentLvl) : 0;
    }

    //The fluid surface drop below the top of its cell, in blocks. Copies of FLUID_SURFACE_DROP_NEAR and
    // FLUID_SURFACE_DROP_FAR in lod/fluid.glsl: change them together
    private static final float FLUID_SURFACE_DROP_NEAR = 0.125f;
    private static final float FLUID_SURFACE_DROP_FAR = 1.125f;

    //The drop is in blocks at every level, and a cell of level lvl is 2^lvl blocks tall
    private static int fluidSurfaceDepth(int lvl) {
        float dropInBlocks = lvl == 0 ? FLUID_SURFACE_DROP_NEAR : FLUID_SURFACE_DROP_FAR;
        return Math.min(62, Math.round(dropInBlocks * 64 / (1 << lvl)));
    }

    public void free() {
        this.quadBuffer.free();
    }
}
