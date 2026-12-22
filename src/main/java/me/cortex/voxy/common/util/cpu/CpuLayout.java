package me.cortex.voxy.common.util.cpu;

import com.sun.jna.platform.win32.Kernel32Util;
import com.sun.jna.platform.win32.WinNT;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.util.ThreadUtils;
import org.lwjgl.system.Platform;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;

//Represents the layout of the current cpu running on
public class CpuLayout {
    private CpuLayout(){}

    public static void setThreadAffinity(Core... cores) {
        if (LINUX != null) {
            setThreadAffinity(LINUX.expand(cores));
            return;
        }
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
            ThreadUtils.schedSetaffinityLinux(linuxMasks(affinities));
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

    // A Linux affinity group is one word in cpu_set_t, independent of socket IDs.
    static long[] linuxMasks(Affinity... affinities) {
        int words = 0;
        for (var a : affinities) words = Math.max(words, Short.toUnsignedInt(a.group) + 1);
        var masks = new long[words];
        for (var a : affinities) masks[Short.toUnsignedInt(a.group)] |= a.msk;
        return masks;
    }

    // The public Core record has one mask. Keep any SMT siblings above its first
    // 64-bit word separately so selecting a core includes every online thread.
    record LinuxLayout(Core[] cores, Map<Affinity, List<Affinity>> siblings) {
        Affinity[] expand(Core... selected) {
            var result = new ArrayList<Affinity>(selected.length);
            for (var core : selected) {
                result.add(core.affinity);
                result.addAll(siblings.getOrDefault(core.affinity, List.of()));
            }
            return result.toArray(Affinity[]::new);
        }
    }

    static LinuxLayout linuxLayout(Path root) throws IOException {
        // 26.4 no longer bundles OSHI. Match its Linux package/core and cpu_capacity inputs.
        record PhysicalCore(int socket, int core) {}
        var threads = new HashMap<PhysicalCore, BitSet>();
        var nonzeroCapacity = new HashSet<PhysicalCore>();
        try (var cpus = Files.newDirectoryStream(root, path -> path.getFileName().toString().matches("cpu[0-9]+"))) {
            for (var cpu : cpus) {
                if (optionalInt(cpu.resolve("online"), 1) == 0) continue;
                int id = Integer.parseInt(cpu.getFileName().toString().substring(3));
                if (id / Long.SIZE > 0xffff) throw new IOException("Unsupported processor number " + id);
                var topology = cpu.resolve("topology");
                var key = new PhysicalCore(Integer.parseInt(Files.readString(topology.resolve("physical_package_id")).trim()),
                        Integer.parseInt(Files.readString(topology.resolve("core_id")).trim()));
                threads.computeIfAbsent(key, ignored -> new BitSet()).set(id);
                if (optionalInt(cpu.resolve("cpu_capacity"), 0) != 0) nonzeroCapacity.add(key);
            }
        }
        if (threads.isEmpty()) throw new IOException("No online CPU topology in sysfs");
        var cores = new Core[threads.size()];
        var siblings = new HashMap<Affinity, List<Affinity>>();
        int i = 0;
        for (var entry : threads.entrySet()) {
            var ids = entry.getValue();
            var words = ids.toLongArray();
            int first = ids.nextSetBit(0) / Long.SIZE;
            var primary = new Affinity(words[first], (short) first);
            for (int j = first + 1; j < words.length; ++j) {
                if (words[j] != 0) siblings.computeIfAbsent(primary, ignored -> new ArrayList<>())
                        .add(new Affinity(words[j], (short) j));
            }
            cores[i++] = new Core(!nonzeroCapacity.isEmpty() && !nonzeroCapacity.contains(entry.getKey()), primary);
        }
        sort(cores);
        return new LinuxLayout(cores, siblings);
    }

    private static int optionalInt(Path path, int fallback) {
        try {
            return Integer.parseInt(Files.readString(path).trim());
        } catch (IOException | NumberFormatException ignored) {
            return fallback;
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
    private static final LinuxLayout LINUX;
    static {
        Core[] cores = null;
        LinuxLayout linux = null;
        try {
            if (Platform.get() == Platform.WINDOWS) {
                cores = generateCoreLayoutWindows();
            } else if (Platform.get() == Platform.LINUX) {
                linux = linuxLayout(Path.of("/sys/devices/system/cpu"));
                cores = linux.cores();
            }
        } catch (Exception e) {
            Logger.error("Failed to generate cpu core layout, falling back to null: ", e);
        }
        LINUX = linux;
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
