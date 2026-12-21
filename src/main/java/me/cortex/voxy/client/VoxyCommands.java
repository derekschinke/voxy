package me.cortex.voxy.client;

import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import me.cortex.voxy.client.core.IVoxyRenderSystemHolder;
import me.cortex.voxy.common.DebugUtils;
import me.cortex.voxy.commonImpl.VoxyCommon;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import me.cortex.voxy.commonImpl.importers.DHImporter;
import me.cortex.voxy.commonImpl.importers.WorldImporter;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.LevelResource;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.InvalidPathException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;


public class VoxyCommands {

    public static LiteralArgumentBuilder<FabricClientCommandSource> register() {
        var imports = ClientCommands.literal("import")
                .then(ClientCommands.literal("world")
                        .then(ClientCommands.argument("world_name", StringArgumentType.string())
                                .suggests(VoxyCommands::importWorldSuggester)
                                .executes(VoxyCommands::importWorld)))
                .then(ClientCommands.literal("bobby")
                        .then(ClientCommands.argument("world_name", StringArgumentType.string())
                                .suggests(VoxyCommands::importBobbySuggester)
                                .executes(VoxyCommands::importBobby)))
                .then(ClientCommands.literal("raw")
                        .then(ClientCommands.argument("path", StringArgumentType.string())
                                .executes(VoxyCommands::importRaw)))
                .then(ClientCommands.literal("zip")
                        .then(ClientCommands.argument("zipPath", StringArgumentType.string())
                                .executes(VoxyCommands::importZip)
                                .then(ClientCommands.argument("innerPath", StringArgumentType.string())
                                        .executes(VoxyCommands::importZip))))
                .then(ClientCommands.literal("current")
                        .executes(VoxyCommands::importCurrentWorldIn))
                .then(ClientCommands.literal("cancel")
                        .executes(VoxyCommands::cancelImport));

        if (DHImporter.HasRequiredLibraries) {
            imports = imports
                    .then(ClientCommands.literal("distant_horizons")
                    .then(ClientCommands.argument("sqlDbPath", StringArgumentType.string())
                            .executes(VoxyCommands::importDistantHorizons)));
        }

        var debug = ClientCommands.literal("debug")
                .then(ClientCommands.literal("verifyTLNChildMask")
                        .executes(ctx->verifyTLNs(ctx, false))
                        .then(ClientCommands.argument("attemptRepair", BoolArgumentType.bool())
                                .executes(ctx->verifyTLNs(ctx, BoolArgumentType.getBool(ctx, "attemptRepair"))))
                );

        return ClientCommands.literal("voxy")//.requires((ctx)-> VoxyCommon.getInstance() != null)
                .then(ClientCommands.literal("reload")
                        .executes(VoxyCommands::reloadInstance))
                .then(imports)
                .then(debug);
    }

    private static int reloadInstance(CommandContext<FabricClientCommandSource> ctx) {
        var instance = (VoxyClientInstance)VoxyCommon.getInstance();
        if (instance == null) {
            ctx.getSource().sendError(Component.translatable("Voxy must be enabled in settings to use this"));
            return 1;
        }

        var vrsh = IVoxyRenderSystemHolder.getNullableHolder();
        if (vrsh!=null) {
            vrsh.voxy$shutdownRenderer();
        }

        VoxyCommon.shutdownInstance();
        System.gc();
        VoxyCommon.createInstance();

        var r = Minecraft.getInstance().levelExtractor;
        if (r != null) r.allChanged();
        return 0;
    }

    private static int verifyTLNs(CommandContext<FabricClientCommandSource> ctx, boolean attemptRepair) {
        var instance = VoxyCommon.getInstance();
        if (instance == null) {
            ctx.getSource().sendError(Component.translatable("Voxy must be enabled in settings to use this"));
            return 1;
        }
        if (Minecraft.getInstance().level == null) {
            throw new IllegalStateException("How you even do this");
        }
        var engine = WorldIdentifier.ofEngine(Minecraft.getInstance().level);
        if (engine!=null) {
            DebugUtils.verifyAllTopLevelNodes(engine, attemptRepair);
            return 0;
        }
        return 1;
    }


    private static int importDistantHorizons(CommandContext<FabricClientCommandSource> ctx) {
        var instance = (VoxyClientInstance)VoxyCommon.getInstance();
        if (instance == null) {
            ctx.getSource().sendError(Component.translatable("Voxy must be enabled in settings to use this"));
            return 1;
        }
        var dbFile = new File(ctx.getArgument("sqlDbPath", String.class));
        if (!dbFile.exists()) {
            return 1;
        }
        if (dbFile.isDirectory()) {
            dbFile = dbFile.toPath().resolve("DistantHorizons.sqlite").toFile();
            if (!dbFile.exists()) {
                return 1;
            }
        }

        File dbFile_ = dbFile;
        var engine = WorldIdentifier.ofEngine(Minecraft.getInstance().level);
        if (engine==null)return 1;
        return instance.getImportManager().makeAndRunIfNone(engine, ()->
                new DHImporter(dbFile_, engine, Minecraft.getInstance().level, instance.getServiceManager(), instance.savingServiceRateLimiter))?0:1;
    }

    private static boolean fileBasedImporter(File directory) {
        var instance = (VoxyClientInstance)VoxyCommon.getInstance();
        if (instance == null) {
            return false;
        }

        var engine = WorldIdentifier.ofEngine(Minecraft.getInstance().level);
        if (engine==null) return false;
        return instance.getImportManager().makeAndRunIfNone(engine, ()->{
            var importer = new WorldImporter(engine, Minecraft.getInstance().level, instance.getServiceManager(), instance.savingServiceRateLimiter);
            importer.importRegionDirectoryAsync(directory);
            return importer;
        });
    }

    private static int importRaw(CommandContext<FabricClientCommandSource> ctx) {
        if (VoxyCommon.getInstance() == null) {
            ctx.getSource().sendError(Component.translatable("Voxy must be enabled in settings to use this"));
            return 1;
        }

        return fileBasedImporter(new File(ctx.getArgument("path", String.class)))?0:1;
    }

    private static int importBobby(CommandContext<FabricClientCommandSource> ctx) {
        if (VoxyCommon.getInstance() == null) {
            ctx.getSource().sendError(Component.translatable("Voxy must be enabled in settings to use this"));
            return 1;
        }

        var file = importDirectory(".bobby").resolve(ctx.getArgument("world_name", String.class)).toFile();
        return fileBasedImporter(file)?0:1;
    }

    private static CompletableFuture<Suggestions> importWorldSuggester(CommandContext<FabricClientCommandSource> ctx, SuggestionsBuilder sb) {
        return fileDirectorySuggester(importDirectory("saves"), sb);
    }
    private static CompletableFuture<Suggestions> importBobbySuggester(CommandContext<FabricClientCommandSource> ctx, SuggestionsBuilder sb) {
        return fileDirectorySuggester(importDirectory(".bobby"), sb);
    }

    private static Path importDirectory(String name) {
        return Minecraft.getInstance().gameDirectory.toPath().resolve(name);
    }

    static CompletableFuture<Suggestions> fileDirectorySuggester(Path root, SuggestionsBuilder sb) {
        String input = sb.getRemaining();
        if (!input.isEmpty() && (input.charAt(0) == '"' || input.charAt(0) == '\'')) {
            String quote = input.substring(0, 1);
            input = input.substring(1);
            if (input.endsWith(quote)) input = input.substring(0, input.length() - 1);
            input = input.replace("\\" + quote, quote);
        }
        input = input.replace("\\\\", "/").replace('\\', '/');
        int split = input.lastIndexOf('/') + 1;
        String prefix = input.substring(0, split);
        String remaining = input.substring(split).toLowerCase(Locale.ROOT);
        try {
            Path dir = root.resolve(prefix).normalize();
            if (!dir.startsWith(root.normalize()) || !Files.isDirectory(dir)) return Suggestions.empty();
            try (var entries = Files.list(dir)) {
                entries.filter(Files::isDirectory).forEach(path -> {
                    String name = path.getFileName().toString();
                    if (matchesSubStr(remaining, name)) {
                        sb.suggest(StringArgumentType.escapeIfRequired(prefix + name + "/"));
                    }
                });
            }
        } catch (InvalidPathException | IOException | UncheckedIOException e) {
            me.cortex.voxy.common.Logger.debug(() -> "Cannot complete Voxy import directory: " + e);
            return Suggestions.empty();
        }
        return sb.buildFuture();
    }

    private static int importCurrentWorldIn(CommandContext<FabricClientCommandSource> ctx) {
        if (VoxyCommon.getInstance() == null) {
            ctx.getSource().sendError(Component.translatable("Voxy must be enabled in settings to use this"));
            return 1;
        }

        var localServer = Minecraft.getInstance().getSingleplayerServer();
        if (localServer == null) {
            ctx.getSource().sendError(Component.translatable("You must be in single player to use this command"));
            return 1;
        }
        var regionPath = DimensionType.getStorageFolder(Minecraft.getInstance().level.dimension(), localServer.getWorldPath(LevelResource.ROOT)).resolve("region");
        if ((!regionPath.toFile().exists())||!regionPath.toFile().isDirectory()) {
            ctx.getSource().sendError(Component.translatable("Cannot find region folder for current dimension"));
            return 1;
        }
        return fileBasedImporter(regionPath.toFile())?0:1;
    }

    private static int importWorld(CommandContext<FabricClientCommandSource> ctx) {
        if (VoxyCommon.getInstance() == null) {
            ctx.getSource().sendError(Component.translatable("Voxy must be enabled in settings to use this"));
            return 1;
        }

        var name = ctx.getArgument("world_name", String.class);
        var file = importDirectory("saves").resolve(name);
        if (file.resolve("level.dat").toFile().exists()) {
            var dimFile = DimensionType.getStorageFolder(Minecraft.getInstance().level.dimension(), file)
                    .resolve("region")
                    .toFile();
            if (!dimFile.isDirectory()) return 1;
            return fileBasedImporter(dimFile)?0:1;
        } else {
            if (file.getFileName() == null || !"region".equalsIgnoreCase(file.getFileName().toString())) {
                file = file.resolve("region");
            }
            return fileBasedImporter(file.toFile()) ? 0 : 1;
        }
    }

    private static int importZip(CommandContext<FabricClientCommandSource> ctx) {
        var zip =  new File(ctx.getArgument("zipPath", String.class));
        var innerDir = "region/";
        try {
            innerDir = ctx.getArgument("innerPath", String.class);
        } catch (IllegalArgumentException missingOptionalArgument) {
            // Brigadier omits innerPath when importing the default region directory.
        }

        var instance = (VoxyClientInstance)VoxyCommon.getInstance();
        if (instance == null) {
            ctx.getSource().sendError(Component.translatable("Voxy must be enabled in settings to use this"));
            return 1;
        }
        String finalInnerDir = innerDir;

        var engine = WorldIdentifier.ofEngine(Minecraft.getInstance().level);
        if (engine != null) {
            return instance.getImportManager().makeAndRunIfNone(engine, () -> {
                var importer = new WorldImporter(engine, Minecraft.getInstance().level, instance.getServiceManager(), instance.savingServiceRateLimiter);
                importer.importZippedRegionDirectoryAsync(zip, finalInnerDir);
                return importer;
            }) ? 0 : 1;
        }
        return 1;
    }

    private static int cancelImport(CommandContext<FabricClientCommandSource> ctx) {
        var instance = (VoxyClientInstance)VoxyCommon.getInstance();
        if (instance == null) {
            ctx.getSource().sendError(Component.translatable("Voxy must be enabled in settings to use this"));
            return 1;
        }
        var world = WorldIdentifier.ofEngineNullable(Minecraft.getInstance().level);
        if (world != null) {
            return instance.getImportManager().cancelImport(world)?0:1;
        }
        return 1;
    }

    // Minecraft also completes from the start of each underscore-separated word.
    private static boolean matchesSubStr(String remaining, String suggestion) {
        String lower = suggestion.toLowerCase(Locale.ROOT);
        return lower.startsWith(remaining) || lower.contains("_" + remaining);
    }
}
