package me.cortex.voxy.client;

import me.cortex.voxy.client.core.IVoxyRenderSystemHolder;
import me.cortex.voxy.client.core.util.GPUTiming;
import me.cortex.voxy.commonImpl.VoxyCommon;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.core.registries.BuiltInClientRegistries;
import net.minecraft.client.core.registries.ClientRegistries;
import net.minecraft.client.gui.components.debug.DebugScreenDisplayer;
import net.minecraft.client.gui.components.debug.DebugScreenEntry;
import net.minecraft.client.gui.components.debug.DebugScreenEntryStatus;
import net.minecraft.core.Registry;
import net.minecraft.core.WritableRegistry;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;

// The JVM resolves fields by both name and descriptor. Clients compiled
// for 26.4 use the inherited ResourceKey, older ones use the Identifier.
class RegistryDebugKeys {
    public static final ResourceKey<DebugScreenEntry> GPU_DEBUG = ResourceKey.create(
            ClientRegistries.DEBUG_SCREEN_ENTRY, Identifier.fromNamespaceAndPath("voxy", "gpu_debug"));
}

public class DebugEntries extends RegistryDebugKeys {
    public static final ResourceKey<DebugScreenEntry> VERSION = key("version");
    public static final ResourceKey<DebugScreenEntry> GPU_DEBUG_KEY = RegistryDebugKeys.GPU_DEBUG;
    public static final Identifier GPU_DEBUG = GPU_DEBUG_KEY.identifier();

    public static void init() {
        register(BuiltInClientRegistries.DEBUG_SCREEN_ENTRY);
    }

    public static void init(WritableRegistry<DebugScreenEntry> registry) {
        register(registry);
    }

    private static void register(Registry<DebugScreenEntry> registry) {
        Registry.register(registry, VERSION, new DebugScreenEntry() {
            @Override
            public void display(DebugScreenDisplayer lines, @Nullable Level level, @Nullable LevelChunk levelChunk, @Nullable LevelChunk levelChunk2) {
                if (!VoxyCommon.isAvailable()) {
                    lines.addPriorityLine(ChatFormatting.RED + "voxy-"+VoxyCommon.MOD_VERSION);//Voxy installed, not avalible
                    return;
                }
                var instance = VoxyCommon.getInstance();
                if (instance == null) {
                    lines.addPriorityLine(ChatFormatting.YELLOW + "voxy-" + VoxyCommon.MOD_VERSION);//Voxy avalible, no instance active
                    return;
                }
                //Voxy instance active
                lines.addPriorityLine((IVoxyRenderSystemHolder.getNullable()==null?ChatFormatting.DARK_GREEN:ChatFormatting.GREEN)+"voxy-"+VoxyCommon.MOD_VERSION);
            }
        });

        Registry.register(registry, key("debug"), new VoxyDebugScreenEntry());

        Registry.register(registry, GPU_DEBUG_KEY, new DebugScreenEntry() {
            @Override
            public void display(DebugScreenDisplayer debugScreenDisplayer, @Nullable Level level, @Nullable LevelChunk levelChunk, @Nullable LevelChunk levelChunk2) {

            }
        });
    }

    private static ResourceKey<DebugScreenEntry> key(String path) {
        return ResourceKey.create(ClientRegistries.DEBUG_SCREEN_ENTRY, Identifier.fromNamespaceAndPath("voxy", path));
    }

    private static boolean previousGpuDebugEnabled = false;
    /** Also accept the identifier-based 26.3 debug registry. */
    public static void onRebuild(Map<?, DebugScreenEntryStatus> allStatuses, List<?> enabled) {
        var modern = allStatuses.get(GPU_DEBUG_KEY);
        updateGpuDebug(modern != null ? modern : allStatuses.getOrDefault(GPU_DEBUG, DebugScreenEntryStatus.NEVER));
    }

    public static void onRegistryRebuild(Map<ResourceKey<DebugScreenEntry>, DebugScreenEntryStatus> allStatuses) {
        updateGpuDebug(allStatuses.getOrDefault(GPU_DEBUG_KEY, DebugScreenEntryStatus.NEVER));
    }

    private static void updateGpuDebug(DebugScreenEntryStatus entry) {
        if ((entry!=DebugScreenEntryStatus.NEVER)!=previousGpuDebugEnabled) {
            previousGpuDebugEnabled ^= true;

            GPUTiming.INSTANCE.setEnabled(previousGpuDebugEnabled);
            RenderStatistics.enabled = previousGpuDebugEnabled;
            var renderer = Minecraft.getInstance().levelExtractor;
            if (renderer!=null)renderer.allChanged();
        }
    }
}
