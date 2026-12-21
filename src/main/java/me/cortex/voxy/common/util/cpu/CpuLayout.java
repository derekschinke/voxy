package me.cortex.voxy.common.util.cpu;

import com.sun.jna.platform.win32.Kernel32Util;
import com.sun.jna.platform.win32.WinNT;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.util.ThreadUtils;
import org.lwjgl.system.Platform;

import java.util.Arrays;
import java.util.Random;

//Represents the layout of the current cpu running on
public class CpuLayout {
    private CpuLayout(){}

    public static void setThreadAffinity(Core... cores) {
        var affinity = new Affinity[cores.length];
        for (int i = 0; i < cores.length; i++) {
            affinity[i] = cores[i].affinity;
        }
        setThreadAffinity(affinity);
    }

    public static void setThreadAffinity(Affinity... affinities) {
        var platform = Platform.get();
        if (platform == Platform.WINDOWS) {
            long[] msks = new long[affinities.length];
            short[] groups = new short[affinities.length];Arrays.fill(groups, (short) -1);
            int i = 0;
            for (var a : affinities) {
                int idx;
                for (idx = 0; idx<i && groups[idx]!=a.group; idx++);
                if (idx == i) {groups[idx] = a.group; i++;}
                msks[idx] |= a.msk;
            }
            ThreadUtils.SetThreadSelectedCpuSetMasksWin32(Arrays.copyOf(msks, i), Arrays.copyOf(groups, i));
        } else if (platform == Platform.LINUX) {
            Arrays.sort(affinities, (a, b) -> a.group - b.group);
            long[] msks = new long[affinities.length];
            for (int i=0; i<affinities.length; i++) {
                msks[i] = affinities[i].msk;
            }
            ThreadUtils.schedSetaffinityLinux(msks);
        } else {
            Logger.error("Don't know how to set thread affinity on this platform.");
        }
    }

    private static Core[] generateCoreLayoutWindows() {
        var cores = Kernel32Util.getLogicalProcessorInformationEx(WinNT.LOGICAL_PROCESSOR_RELATIONSHIP.RelationProcessorCore);
        boolean allSameClass = true;
        for (var coreO : cores) {
            var core = (WinNT.PROCESSOR_RELATIONSHIP) coreO;
            allSameClass &= core.efficiencyClass == 0;
        }

        int i = 0;
        var res = new Core[cores.length];
        for (var coreO : cores) {
            var core = (WinNT.PROCESSOR_RELATIONSHIP) coreO;
            boolean smt = (core.flags&1)==1;
            byte eclz = core.efficiencyClass;
            if (core.groupMask.length!=1) {
                throw new IllegalStateException("Unsupported architecture");
            }
            var msk = core.groupMask[0].mask.longValue();
            if (Long.bitCount(msk)>1 != smt) {
                throw new IllegalStateException("Logic issue");
            }
            res[i++] = new Core((!allSameClass)&&eclz==0, new Affinity(msk, core.groupMask[0].group));
        }
        sort(res);
        return res;
    }

    private static Core[] generateCoreLayoutLinux() {
        //Minecraft 26.4 no longer ships oshi, so the topology is read from sysfs instead.
        var cpus = new java.io.File("/sys/devices/system/cpu")
                .listFiles((dir, name) -> name.matches("cpu[0-9]+"));
        if (cpus == null || cpus.length == 0) {
            throw new IllegalStateException("No cpu topology in sysfs");
        }
        Int2ObjectOpenHashMap<long[]> masks = new Int2ObjectOpenHashMap<>();
        Int2ObjectOpenHashMap<Integer> groups = new Int2ObjectOpenHashMap<>();
        for (var cpu : cpus) {
            int id = Integer.parseInt(cpu.getName().substring(3));
            String pkg = readSysfs(cpu, "topology/physical_package_id");
            String core = readSysfs(cpu, "topology/core_id");
            if (pkg == null || core == null) {
                throw new IllegalStateException("Missing topology for " + cpu.getName());
            }
            int key = (pkg + ":" + core).hashCode();
            var mask = masks.get(key);
            if (mask == null) {
                mask = new long[1];
                masks.put(key, mask);
                groups.put(key, Integer.valueOf(pkg));
            }
            mask[0] |= 1L << id;
        }

        var cores = new Core[masks.size()];
        int i = 0;
        for (var entry : masks.int2ObjectEntrySet()) {
            cores[i++] = new Core(false, new Affinity(entry.getValue()[0], groups.get(entry.getIntKey()).shortValue()));
        }
        sort(cores);
        return cores;
    }

    private static String readSysfs(java.io.File cpu, String path) {
        try {
            return java.nio.file.Files.readString(new java.io.File(cpu, path).toPath()).trim();
        } catch (java.io.IOException e) {
            return null;
        }
    }


    private static void sort(Core[] cores) {
        Arrays.sort(cores, (a,b)->{
            if (a.isEfficiency == b.isEfficiency) {
                int c = Short.compareUnsigned(a.affinity.group, b.affinity.group);
                if (c==0) {
                    return Long.compareUnsigned(a.affinity.msk, b.affinity.msk);
                }
                return c;
            } else {
                return a.isEfficiency?1:-1;
            }
        });
    }

    public record Affinity(long msk, short group) {}
    public record Core(boolean isEfficiency, Affinity affinity) {

    }

    public static final Core[] CORES;
    static {
        Core[] cores = null;
        try {
            if (Platform.get() == Platform.WINDOWS) {
                cores = generateCoreLayoutWindows();
            } else if (Platform.get() == Platform.LINUX) {
                cores = generateCoreLayoutLinux();
            }
        } catch (Exception e) {
            Logger.error("Failed to generate cpu core layout, falling back to null: ", e);
        }
        CORES = cores;
    }

    public static void main(String[] args) throws InterruptedException {
        System.err.println(Arrays.toString(CORES));
        setThreadAffinity(CORES[0], CORES[1]);
        for (int i = 0; i < 20; i++) {
            int finalI = i;
            new Thread(()->{
                setThreadAffinity(CORES[finalI&3]);
                Random r = new Random();
                int j= 0;
                while (r.nextLong()!=0) {
                    j++;
                }
                System.out.println(j);
            }).start();
        }
        while (true) {
            Thread.sleep(100);
        }
    }

    public static int getCoreCount() {
        if (CORES==null) {
            return Runtime.getRuntime().availableProcessors();
        } else {
            return CORES.length;
        }
    }
}
