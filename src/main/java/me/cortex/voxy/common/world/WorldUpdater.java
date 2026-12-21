package me.cortex.voxy.common.world;

import me.cortex.voxy.common.voxelization.VoxelizedSection;
import me.cortex.voxy.common.voxelization.WorldVoxilizedSectionMipper;
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.commonImpl.VoxyCommon;

import static me.cortex.voxy.common.world.WorldEngine.*;

public class WorldUpdater {
    //Executes an update to the world and automatically updates all the parent mip layers up to level 4 (e.g. where 1 chunk section is 1 block big)

    //NOTE: THIS RUNS ON THE THREAD IT WAS EXECUTED ON, when this method exits, the calling method may assume that VoxelizedSection is no longer needed
    public static void insertUpdate(WorldEngine into, VoxelizedSection section) {
        insertUpdate(into, section, null);
    }

    /**
     * Partial imports supply one flag per column, indexed by z * 16 + x.
     * They must merge with the current L0 data before deriving parent LODs.
     */
    public static void insertUpdate(WorldEngine into, VoxelizedSection section, boolean[] presentColumns) {
        if (presentColumns != null && presentColumns.length != 256) throw new IllegalArgumentException("Column mask size");
        if (VoxyCommon.IS_MINE_IN_ABYSS) {
            int sector = (section.x+512)>>10;
            section.setPosition(section.x-(sector<<10), section.y+16+(256-32-sector*30), section.z);
        }

        var base = into.acquire(0, section.x >> 1, section.y >> 1, section.z >> 1);
        try {
            // A client ingest can race an import of the same chunk. Keep merging, writing
            // the block counts and propagating the final mips in a single writer order.
            synchronized (base) {
                if (presentColumns != null) {
                    mergeMissingColumns(section, base, presentColumns);
                    WorldVoxilizedSectionMipper.mipSection(section, into.getMapper());
                }
                propagate(into, section, base);
            }
        } finally {
            base.release();
        }
    }

    static void mergeMissingColumns(VoxelizedSection section, WorldSection base, boolean[] present) {
        int offset = (section.x & 1) * 16 + (section.z & 1) * 512 + (section.y & 1) * 16384;
        int count = 0;
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int index = y * 256 + z * 16 + x;
                    if (!present[index & 255]) {
                        section.section[index] = base.data[offset + WorldSection.getIndex(x, y, z)];
                    }
                    count += Mapper.isNotAirInt(section.section[index]);
                }
            }
        }
        section.lvl0NonAirCount = count;
    }

    private static void propagate(WorldEngine into, VoxelizedSection section, WorldSection base) {
        WorldSection previous = null;
        try {
            for (int lvl = 0; lvl <= MAX_LOD_LAYER; lvl++) {
                var current = lvl == 0 ? base : into.acquire(lvl,
                        section.x >> (lvl + 1), section.y >> (lvl + 1), section.z >> (lvl + 1));
                try {
                    int childChange = previous == null ? 0 : current.updateEmptyChildState(previous);
                    if (previous != null && previous != base) previous.release();
                    previous = null;
                    long status = insertSectionLvlIntoWorld(section, current);
                    boolean changed = (status & 1) != 0;
                    if (lvl == 0) {
                        int delta = section.lvl0NonAirCount - (int) (status >>> 1);
                        if (delta != 0) {
                            current.addNonEmptyBlockCount(delta);
                            childChange = current.updateLvl0State() ? 2 : 0;
                        }
                    }
                    if (changed || childChange != 0) {
                        int neighbors = 0;
                        if (changed) {
                            neighbors |= ((section.y^(section.y-1))>>(lvl+1))==0?0:1<<0;
                            neighbors |= ((section.y^(section.y+1))>>(lvl+1))==0?0:1<<1;
                            neighbors |= ((section.x^(section.x-1))>>(lvl+1))==0?0:1<<2;
                            neighbors |= ((section.x^(section.x+1))>>(lvl+1))==0?0:1<<3;
                            neighbors |= ((section.z^(section.z-1))>>(lvl+1))==0?0:1<<4;
                            neighbors |= ((section.z^(section.z+1))>>(lvl+1))==0?0:1<<5;
                        }
                        into.markDirty(current, (changed ? UPDATE_TYPE_BLOCK_BIT : 0) |
                                (childChange != 0 ? UPDATE_TYPE_CHILD_EXISTENCE_BIT : 0), neighbors);
                    }
                    if (childChange == 2) previous = current;
                    else if (!changed) break;
                } finally {
                    if (current != base && current != previous) current.release();
                }
            }
        } finally {
            if (previous != null && previous != base) previous.release();
        }
    }

    //Exposed for JMH benchmark
    public static long insertSectionLvlIntoWorld(VoxelizedSection section, WorldSection worldSection) {
        final long[] vdat = section.section;
        final int lvl = worldSection.lvl;

        final int msk = (1<<(lvl+1))-1;
        final int bx = (section.x&msk)<<(4-lvl);
        final int by = (section.y&msk)<<(4-lvl);
        final int bz = (section.z&msk)<<(4-lvl);

        int nonAirCount = 0;
        boolean didStateChange = false;


        //TODO: remove the nonAirCountDelta stuff if level != 0

        {//Do a bunch of funny math
            var secD = worldSection.data;
            int baseSec = bx | (bz << 5) | (by << 10);
            if (lvl == 0) {
                final int secMsk = 0b1100|(0xf << 5) | (0xf << 10);
                final int iSecMsk1 = (~secMsk) + 1;

                int secIdx = 0;

                //TODO rotate the loop parralelization
                // i.e. instead of doing 4 consecutive blocks, which would all be in the same cache line
                // do 4 seperate rows so they are in different cache lines, should allow
                // more instruction pipelining (in theory)
                for (int i = 0; i <= 0xFFF; i+=4) {
                    int cSecIdx = secIdx + baseSec;
                    secIdx = (secIdx + iSecMsk1) & secMsk;

                    long oldId0 = secD[cSecIdx+0]; secD[cSecIdx+0] = vdat[i+0];
                    long oldId1 = secD[cSecIdx+1]; secD[cSecIdx+1] = vdat[i+1];
                    long oldId2 = secD[cSecIdx+2]; secD[cSecIdx+2] = vdat[i+2];
                    long oldId3 = secD[cSecIdx+3]; secD[cSecIdx+3] = vdat[i+3];

                    nonAirCount += Mapper.isNotAirInt(oldId0); didStateChange |= vdat[i+0] != oldId0;
                    nonAirCount += Mapper.isNotAirInt(oldId1); didStateChange |= vdat[i+1] != oldId1;
                    nonAirCount += Mapper.isNotAirInt(oldId2); didStateChange |= vdat[i+2] != oldId2;
                    nonAirCount += Mapper.isNotAirInt(oldId3); didStateChange |= vdat[i+3] != oldId3;
                }
            } else {
                int baseVIdx = VoxelizedSection.getBaseIndexForLevel(lvl);

                int secMsk = 0xF >> lvl;
                secMsk |= (secMsk << 5) | (secMsk << 10);
                int iSecMsk1 = (~secMsk) + 1;

                int secIdx = 0;
                //TODO: manually unroll and do e.g. 4 iterations per loop
                for (int i = baseVIdx; i <= (0xFFF >> (lvl * 3)) + baseVIdx; i++) {
                    int cSecIdx = secIdx + baseSec;
                    secIdx = (secIdx + iSecMsk1) & secMsk;
                    long newId = vdat[i];
                    long oldId = secD[cSecIdx];
                    didStateChange |= newId != oldId;
                    secD[cSecIdx] = newId;
                }
            }
        }

        long status = 0;
        status |= didStateChange?1:0;
        status |= Integer.toUnsignedLong(nonAirCount)<<1;//VERY VERY VERY IMPORTANT NOTE: IS 13 BITS BIG NOT 12 BITS (since it can be 4096 which is 6 bits large)
        return status;
    }
}
