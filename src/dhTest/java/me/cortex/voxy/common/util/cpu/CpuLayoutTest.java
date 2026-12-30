package me.cortex.voxy.common.util.cpu;

import me.cortex.voxy.common.util.cpu.CpuLayout.Affinity;
import me.cortex.voxy.common.util.cpu.CpuLayout.Core;
import org.lwjgl.system.Platform;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;

/** Exercise sysfs parsing and CPU-set selection without changing the test process's affinity. */
public final class CpuLayoutTest {
    private static void cpu(Path root, int id, int socket, int core, String capacity) throws IOException {
        var cpu = root.resolve("cpu" + id);
        var topology = Files.createDirectories(cpu.resolve("topology"));
        Files.writeString(topology.resolve("physical_package_id"), socket + "\n");
        Files.writeString(topology.resolve("core_id"), core + "\n");
        if (capacity != null) Files.writeString(cpu.resolve("cpu_capacity"), capacity + "\n");
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void missing(Path root) throws IOException {
        try {
            CpuLayout.linuxLayout(root);
            throw new AssertionError("Partial topology was accepted");
        } catch (IOException expected) {
            // Missing topology must let the caller fall back to the JVM processor count.
        }
    }

    public static void main(String[] args) throws Exception {
        var root = Files.createTempDirectory("voxy-cpu-layout-");
        try {
            Files.createDirectories(root.resolve("cpufreq"));
            Files.writeString(Files.createDirectories(root.resolve("cpu4")).resolve("online"), "0\n");
            missing(root);
            cpu(root, 0, 0, 0, null);
            cpu(root, 1, 0, 1, "0");
            cpu(root, 3, 0, 1, "0");
            cpu(root, 2, 1, 0, "unknown");
            Files.writeString(root.resolve("cpu1/online"), "1\n");
            var uniform = CpuLayout.linuxLayout(root);
            check(uniform.cores().length == 3, "SMT, repeated socket-local IDs and offline CPUs");
            check(Arrays.stream(uniform.cores()).noneMatch(Core::isEfficiency), "Unavailable capacities");
            check(Arrays.equals(CpuLayout.linuxMasks(uniform.expand(uniform.cores())), new long[]{15}), "Mask union");

            cpu(root, 1, 0, 1, "1024");
            cpu(root, 3, 0, 1, "1024");
            cpu(root, 63, 0, 2, "512");
            var mixed = CpuLayout.linuxLayout(root);
            check(Arrays.equals(mixed.cores(), new Core[]{
                    new Core(false, new Affinity(10, (short) 0)),
                    new Core(false, new Affinity(Long.MIN_VALUE, (short) 0)),
                    new Core(true, new Affinity(1, (short) 0)),
                    new Core(true, new Affinity(4, (short) 0))}), "26.3 capacity rule and unsigned mask ordering");

            cpu(root, 64, 1, 1, "1024");
            cpu(root, 128, 0, 1, "1024");
            cpu(root, 192, 0, 1, "1024");
            var large = CpuLayout.linuxLayout(root);
            check(large.cores().length == 5, "A split SMT core must count only once");
            var split = large.cores()[0];
            check(Arrays.equals(CpuLayout.linuxMasks(large.expand(split)), new long[]{10, 0, 1, 1}), "Split SMT mask");
            check(Arrays.equals(CpuLayout.linuxMasks(large.expand(large.cores()[2])), new long[]{0, 1}), "CPU 64");
            check(Arrays.equals(CpuLayout.linuxMasks(large.expand(large.cores())),
                    new long[]{Long.MIN_VALUE | 15, 1, 1, 1}), "All online CPUs");
            var masks = new Affinity[]{new Affinity(2, (short) 2), new Affinity(4, (short) 0), new Affinity(1, (short) 2)};
            check(Arrays.equals(CpuLayout.linuxMasks(masks), new long[]{4, 0, 3}) && masks[0].group() == 2, "Sparse group merge");
            Files.delete(root.resolve("cpu1/topology/core_id"));
            missing(root);

            if (Platform.get() == Platform.MACOSX) {
                check(CpuLayout.CORES == null && CpuLayout.getCoreCount() == Runtime.getRuntime().availableProcessors(),
                        "macOS must keep the JVM fallback");
            }
            if (Platform.get() == Platform.WINDOWS) {
                check(CpuLayout.CORES != null && CpuLayout.CORES.length > 0, "Windows CPU discovery fell back");
                var groups = new java.util.HashMap<Short, Long>();
                for (var core : CpuLayout.CORES) {
                    var affinity = core.affinity();
                    long existing = groups.getOrDefault(affinity.group(), 0L);
                    check(affinity.msk() != 0 && (existing & affinity.msk()) == 0, "Empty or overlapping native masks");
                    groups.put(affinity.group(), existing | affinity.msk());
                }
                int logical = groups.values().stream().mapToInt(Long::bitCount).sum();
                int active = com.sun.jna.NativeLibrary.getInstance("kernel32")
                        .getFunction("GetActiveProcessorCount", com.sun.jna.Function.ALT_CONVENTION)
                        .invokeInt(new Object[]{(short) 0xffff});
                check(logical == active, "Windows mask coverage " + logical + " vs active processors " + active);
                System.out.printf("PASS Windows native topology %d cores, %d threads in %d groups%n",
                        CpuLayout.getCoreCount(), logical, groups.size());
            }
            System.out.println("PASS Linux sysfs fallback, capacity, SMT, offline CPUs, socket isolation and 193-bit affinity");
        } finally {
            try (var paths = Files.walk(root)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }
}
