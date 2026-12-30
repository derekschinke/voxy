package me.cortex.voxy.client;

import com.mojang.brigadier.CommandDispatcher;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.MixinGateTest;
import me.cortex.voxy.commonImpl.importers.DHImporter;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.resources.Identifier;

import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

public final class ClientIntegrationTest {
    public static void main(String[] args) throws Exception {
        if (args.length != 0) {
            Logger.SHUTUP = true;
            boolean expected = Boolean.parseBoolean(args[1]);
            for (int i = 0; i < 5; i++) {
                if (VoxyClient.acquireExclusiveLock(Path.of(args[0])) != expected)
                    throw new AssertionError("Unexpected exclusive lock result " + i);
            }
            return;
        }
        checkLock();
        me.cortex.voxy.client.compat.ReplayCacheTest.check();
        MixinGateTest.check();
        checkCommands();
        if (VoxyClient.getOcclusionDebugState() != 0 || VoxyClient.disableSodiumChunkRender())
            throw new AssertionError("Upstream disables occlusion debugging");
        if (DebugEntries.class.getField("GPU_DEBUG").getType() != Identifier.class)
            throw new AssertionError("Legacy debug identifier");
        DebugEntries.class.getMethod("onRebuild", Map.class, List.class);
        DebugEntries.class.getMethod("onRegistryRebuild", Map.class);
        DebugEntries.class.getMethod("init", net.minecraft.core.WritableRegistry.class);
        var lookup = java.lang.invoke.MethodHandles.publicLookup();
        lookup.findStaticGetter(DebugEntries.class, "GPU_DEBUG", Identifier.class);
        lookup.findStaticGetter(DebugEntries.class, "GPU_DEBUG", net.minecraft.resources.ResourceKey.class);
        System.out.println("PASS debug descriptors and occlusion defaults");
    }

    private static void checkCommands() {
        var dispatcher = new CommandDispatcher<FabricClientCommandSource>();
        dispatcher.register(VoxyCommands.register());
        var valid = List.of("reload", "import world \"World One\"", "import bobby \"a/b\"", "import raw \"a b/region\"",
                "import zip a.zip", "import zip a.zip \"path/region\"", "import current", "import cancel",
                "debug verifyTLNChildMask", "debug verifyTLNChildMask true", "debug verifyTLNChildMask false");
        var invalid = List.of("reload extra", "import world", "import bobby", "import raw", "import zip",
                "import zip a b c", "import cancel unknown", "import current world", "debug verifyTLNChildMask invalid");
        for (String suffix : valid) checkParse(dispatcher, suffix, true);
        for (String suffix : invalid) checkParse(dispatcher, suffix, false);
        checkParse(dispatcher, "import distant_horizons \"World One/DistantHorizons.sqlite\"", DHImporter.HasRequiredLibraries);
        System.out.println("PASS 21 command parses, DH available=" + DHImporter.HasRequiredLibraries);
    }

    private static void checkParse(CommandDispatcher<FabricClientCommandSource> dispatcher, String suffix, boolean expect) {
        var parse = dispatcher.parse("voxy " + suffix, (FabricClientCommandSource) null);
        boolean accepted = !parse.getReader().canRead() && parse.getContext().getCommand() != null;
        if (accepted != expect) throw new AssertionError("Unexpected parse of " + suffix);
    }

    private static void checkLock() throws Exception {
        Path root = Files.createTempDirectory("voxy-client-lock");
        try {
            Path dir = Files.createDirectory(root.resolve(".voxy"));
            Path file = Files.writeString(dir.resolve("voxy.lock"), "preserve");
            try (var channel = FileChannel.open(file, StandardOpenOption.WRITE); var lock = channel.lock()) {
                runChild(root, false);
                if (!lock.isValid()) throw new AssertionError("Lost lock");
            }
            runChild(root, true);
            runChild(root, true);
            if (!Files.readString(file).equals("preserve")) throw new AssertionError("Lock file truncated");
            runChild(file, false);
            System.out.println("PASS 4 lock processes, busy, repeat, reacquire and bad path");
        } finally {
            try (var tree = Files.walk(root)) {
                for (var path : tree.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }

    private static void runChild(Path folder, boolean expect) throws Exception {
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Dvoxy.standaloneTest=true", "-cp", System.getProperty("java.class.path"),
                ClientIntegrationTest.class.getName(), folder.toString(), Boolean.toString(expect)).inheritIO().start();
        try {
            if (!process.waitFor(20, TimeUnit.SECONDS) || process.exitValue() != 0)
                throw new AssertionError("Lock probe failed or hung");
        } finally {
            if (process.isAlive()) process.destroyForcibly().waitFor();
        }
    }
}
