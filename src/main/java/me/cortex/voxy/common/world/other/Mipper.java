package me.cortex.voxy.common.world.other;

import me.cortex.voxy.common.RenderingPolicy;
import static me.cortex.voxy.common.world.other.Mapper.withLight;

//Mipper for data
public class Mipper {
    //TODO: compute the opacity of the block then mip w.r.t those blocks
    // as distant horizons done


    //TODO: also pass in the level its mipping from, cause at lower levels you want to preserve block details
    // but at higher details you want more air



    //TODO: instead of opacity only, add a level to see if the visual bounding box allows for seeing through top down etc
    private static final boolean WATER_FIRST_MIP = Boolean.getBoolean("voxy.waterFirstMip");
    // Changes newly reduced sections only. Use a separate cache for comparisons.
    private static final boolean UPSTREAM_LIGHT = RenderingPolicy.upstreamMipLight();

    //Sky light of the brightest of the eight cells, and the same for block light.
    private static int brightestLight(long I000, long I100, long I001, long I101,
                                      long I010, long I110, long I011, long I111) {
        int skyLight = Math.max(Math.max(Math.max(Mapper.getLightId(I000)&0xF, Mapper.getLightId(I100)&0xF),
                                         Math.max(Mapper.getLightId(I001)&0xF, Mapper.getLightId(I101)&0xF)),
                                Math.max(Math.max(Mapper.getLightId(I010)&0xF, Mapper.getLightId(I110)&0xF),
                                         Math.max(Mapper.getLightId(I011)&0xF, Mapper.getLightId(I111)&0xF)));
        int blockLight = Math.max(Math.max(Math.max(Mapper.getLightId(I000)&0xF0, Mapper.getLightId(I100)&0xF0),
                                           Math.max(Mapper.getLightId(I001)&0xF0, Mapper.getLightId(I101)&0xF0)),
                                  Math.max(Math.max(Mapper.getLightId(I010)&0xF0, Mapper.getLightId(I110)&0xF0),
                                           Math.max(Mapper.getLightId(I011)&0xF0, Mapper.getLightId(I111)&0xF0)));
        return blockLight|skyLight;
    }

    public static long mip(long I000, long I100, long I001, long I101,
                           long I010, long I110, long I011, long I111,
                          Mapper mapper) {
        //TODO: do a stable sort on all the entires, w.r.t the opacity and maybe light as a secondary???
        // then select the highest value
        // UPDATE, dumbass, the highest value _is_ the max/min



        //The water-first rule (a cell whose top row holds water stays water) is pulled out:
        //it lifted the LOD sea in the cells that held ground, and the sheet then stepped
        //against the near area (seam gap 14.7 -> 54.2 px, gap 36 -> 117 px on the pose).
        //A reduced cell takes its water from the same row as its neighbours, so the surface
        //stays at one height. -Dvoxy.waterFirstMip=true brings the rule back.
        if (WATER_FIRST_MIP) {
            int fluidIdx = -1;
            if (mapper.isFluidBlock(I111)) {
                fluidIdx = 7;
            } else if (mapper.isFluidBlock(I011)) {
                fluidIdx = 3;
            } else if (mapper.isFluidBlock(I110)) {
                fluidIdx = 6;
            } else if (mapper.isFluidBlock(I010)) {
                fluidIdx = 2;
            }
            if (fluidIdx >= 0) {
                long block = switch (fluidIdx) {
                    case 2 -> I010;
                    case 3 -> I011;
                    case 6 -> I110;
                    default -> I111;
                };
                return UPSTREAM_LIGHT ? block : withLight(block, brightestLight(I000, I100, I001, I101, I010, I110, I011, I111));
            }
        }

        int max = -1;

        //TODO: mip with respect to all the variables, what that means is take whatever has the highest count and return that
        //TODO: also average out the light level and set that as the new light level
        //For now just take the most top corner

        //TODO: i think it needs to compute the _max_ light level, since e.g. if a point is bright irl
        // you can see it from really really damn far away.
        // it could be a heavily weighted average with a huge preference to the top most lighting value
        if (!Mapper.isAir(I111)) {
            max = (mapper.getBlockStateOpacity(I111)<<4)|0b111;
        }
        if (!Mapper.isAir(I110)) {
            max = Math.max((mapper.getBlockStateOpacity(I110)<<4)|0b110, max);
        }
        if (!Mapper.isAir(I011)) {
            max = Math.max((mapper.getBlockStateOpacity(I011)<<4)|0b011, max);
        }
        if (!Mapper.isAir(I010)) {
            max = Math.max((mapper.getBlockStateOpacity(I010)<<4)|0b010, max);
        }
        if (!Mapper.isAir(I101)) {
            max = Math.max((mapper.getBlockStateOpacity(I101)<<4)|0b101, max);
        }
        if (!Mapper.isAir(I100)) {
            max = Math.max((mapper.getBlockStateOpacity(I100)<<4)|0b100, max);
        }
        if (!Mapper.isAir(I001)) {
            max = Math.max((mapper.getBlockStateOpacity(I001)<<4)|0b001, max);
        }
        if (!Mapper.isAir(I000)) {
            max = Math.max((mapper.getBlockStateOpacity(I000)<<4), max);
        }

        if (max != -1) {
            long block = switch (max&0b111) {
                case 0 -> I000;
                case 1 -> I001;
                case 2 -> I010;
                case 3 -> I011;
                case 4 -> I100;
                case 5 -> I101;
                case 6 -> I110;
                case 7 -> I111;
                default -> throw new IllegalStateException("Unexpected value: " + (max&0b111));
            };
            //The block that wins is the most opaque one in the cell, and its own light is
            //the light inside the ground: zero, or nearly zero, a few blocks down. The sea
            //bed is exactly that case, a cell of sand under a cell of water, so the bed of
            //every LOD ocean came out black. Take the light of the brightest of the eight
            //cells instead, which is the light of the air or the water above the ground.
            return UPSTREAM_LIGHT ? block : withLight(block, brightestLight(I000, I100, I001, I101, I010, I110, I011, I111));
        } else {
            int blockLight = (Mapper.getLightId(I000) & 0xF0) + (Mapper.getLightId(I001) & 0xF0) + (Mapper.getLightId(I010) & 0xF0) + (Mapper.getLightId(I011) & 0xF0) +
                    (Mapper.getLightId(I100) & 0xF0) + (Mapper.getLightId(I101) & 0xF0) + (Mapper.getLightId(I110) & 0xF0) + (Mapper.getLightId(I111) & 0xF0);
            int skyLight = (Mapper.getLightId(I000) & 0x0F) + (Mapper.getLightId(I001) & 0x0F) + (Mapper.getLightId(I010) & 0x0F) + (Mapper.getLightId(I011) & 0x0F) +
                    (Mapper.getLightId(I100) & 0x0F) + (Mapper.getLightId(I101) & 0x0F) + (Mapper.getLightId(I110) & 0x0F) + (Mapper.getLightId(I111) & 0x0F);
            blockLight = (blockLight / 8) & 0xF0;
            skyLight = (int) Math.ceil((double) skyLight / 8);

            return withLight(I111, blockLight | skyLight);
        }
    }
}
