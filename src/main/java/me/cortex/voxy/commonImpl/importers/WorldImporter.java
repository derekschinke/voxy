package me.cortex.voxy.commonImpl.importers;

import com.mojang.serialization.Codec;
import com.mojang.serialization.Dynamic;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.thread.Service;
import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.util.Pair;
import me.cortex.voxy.common.voxelization.VoxelizedSection;
import me.cortex.voxy.common.voxelization.WorldConversionFactory;
import me.cortex.voxy.common.voxelization.WorldVoxilizedSectionMipper;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldUpdater;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.util.datafix.fixes.References;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipFile;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

public class WorldImporter implements IDataImporter {
    private final WorldEngine world;
    private final PalettedContainerRO<Holder<Biome>> defaultBiomeProvider;
    private final Codec<PalettedContainerRO<Holder<Biome>>> biomeCodec;
    private final Codec<PalettedContainer<BlockState>> blockStateCodec;
    private final AtomicInteger estimatedTotalChunks = new AtomicInteger();//Slowly converges to the true value
    private final AtomicInteger totalChunks = new AtomicInteger();
    private final AtomicInteger chunksProcessed = new AtomicInteger();

    private final ConcurrentLinkedDeque<Runnable> jobQueue = new ConcurrentLinkedDeque<>();
    private final Service service;

    private volatile boolean isRunning;

    public WorldImporter(WorldEngine worldEngine, Level mcWorld, ServiceManager sm, BooleanSupplier runChecker) {
        this(worldEngine, PalettedContainerFactory.create(mcWorld.registryAccess()), sm, runChecker);
    }

    WorldImporter(WorldEngine worldEngine, PalettedContainerFactory factory, ServiceManager sm, BooleanSupplier runChecker) {
        this.world = worldEngine;
        this.defaultBiomeProvider = factory.createForBiomes();
        this.biomeCodec = factory.biomeContainerCodec();
        this.blockStateCodec = factory.blockStatesContainerCodec();
        this.service = sm.createService(() -> new Pair<>(() -> this.jobQueue.remove().run(), () -> {}),
                3, "World importer", runChecker);
    }

    @Override
    public synchronized void runImport(IUpdateCallback updateCallback, ICompletionCallback completionCallback) {
        if (this.worker != null) throw new IllegalStateException("Importer already started");
        this.world.acquireRef();
        this.isRunning = true;
        this.updateCallback = updateCallback;
        this.worker = new Thread(() -> {
            try {
                if (this.source == null) throw new IOException("Missing import source");
                this.source.read();
                while (this.isRunning && this.chunksProcessed.get() != this.totalChunks.get()) {
                    Thread.sleep(10);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                this.isRunning = false;
            } catch (Exception e) {
                this.outcome = Outcome.FAILED;
                Logger.error("Could not read import source", e);
            } finally {
                if (!this.isRunning) this.outcome = Outcome.CANCELLED;
                try {
                    this.service.shutdown();
                    this.jobQueue.clear();
                } finally {
                    this.world.releaseRef();
                    this.isRunning = false;
                    if (this.outcome == Outcome.COMPLETED && this.failures.get() != 0) {
                        this.outcome = Outcome.PARTIAL;
                    }
                    completionCallback.onCompletion(this.importedChunks.get());
                }
            }
        }, "World importer");
        this.worker.setDaemon(true);
        this.worker.start();
    }

    @Override
    public WorldEngine getEngine() {
        return this.world;
    }

    @Override
    public Outcome outcome() {
        return this.outcome;
    }

    @Override
    public void shutdown() {
        this.isRunning = false;
        awaitWorker(this.worker);
    }

    static void awaitWorker(Thread worker) {
        if (worker == null || Thread.currentThread() == worker) return;
        boolean interrupted = false;
        while (worker.isAlive()) {
            try {
                worker.join();
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    private interface RegionSource {
        void read() throws IOException;
    }

    private RegionSource source;
    private volatile Thread worker;
    private volatile Outcome outcome = Outcome.COMPLETED;
    private IUpdateCallback updateCallback;
    private final AtomicInteger failures = new AtomicInteger();
    private final AtomicInteger importedChunks = new AtomicInteger();
    private final AtomicInteger queuedBytes = new AtomicInteger();
    private static final Pattern REGION_NAME = Pattern.compile("r\\.(-?\\d+)\\.(-?\\d+)\\.mca");

    public void importRegionDirectoryAsync(File directory) {
        this.source = () -> {
            var files = directory.listFiles(file -> file.isFile() && REGION_NAME.matcher(file.getName()).matches());
            if (files == null) throw new IOException("Cannot list " + directory);
            Arrays.sort(files, File::compareTo);
            this.estimatedTotalChunks.set(files.length * 1024);
            for (var file : files) {
                if (!this.isRunning) return;
                try (var input = Files.newInputStream(file.toPath())) {
                    this.readRegion(file.getName(), input, file.length(),
                            name -> Files.newInputStream(file.toPath().resolveSibling(name)));
                } catch (IOException | ArithmeticException | NumberFormatException e) {
                    this.failed("Could not import region " + file, e);
                }
            }
        };
    }

    public void importZippedRegionDirectoryAsync(File zip, String innerDirectory) {
        this.source = () -> {
            var path = innerDirectory.replace('\\', '/');
            var prefix = path.isEmpty() || path.endsWith("/") ? path : path + "/";
            try (var file = ZipFile.builder().setFile(zip).get()) {
                var regions = new ArrayList<ZipArchiveEntry>();
                for (var entries = file.getEntries(); entries.hasMoreElements();) {
                    if (!this.isRunning) return;
                    var entry = entries.nextElement();
                    var name = entry.getName();
                    if (name.startsWith(prefix) && REGION_NAME.matcher(name.substring(prefix.length())).matches()) {
                        regions.add(entry);
                    }
                }
                this.estimatedTotalChunks.set(regions.size() * 1024);
                for (var entry : regions) {
                    if (!this.isRunning) return;
                    try (var input = file.getInputStream(entry)) {
                        this.readRegion(entry.getName().substring(prefix.length()), input, entry.getSize(), name -> {
                            var external = file.getEntry(prefix + name);
                            if (external == null) throw new IOException("Missing external chunk");
                            return file.getInputStream(external);
                        });
                    } catch (IOException | ArithmeticException | NumberFormatException e) {
                        this.failed("Could not import region " + entry.getName(), e);
                    }
                }
            }
        };
    }

    private void readRegion(String name, InputStream input, long size, RegionReader.ExternalStream external) throws IOException {
        var matcher = REGION_NAME.matcher(name);
        if (!matcher.matches()) throw new IOException("Invalid region file name " + name);
        int x = Integer.parseInt(matcher.group(1));
        int z = Integer.parseInt(matcher.group(2));
        int before = this.totalChunks.get();
        try {
            RegionReader.read(input, size, x, z, external, () -> this.isRunning, this::submit,
                    reason -> this.failed(name, reason));
        } finally {
            this.estimatedTotalChunks.addAndGet(this.totalChunks.get() - before - 1024);
        }
    }

    private void failed(String reason, Object details) {
        this.failures.incrementAndGet();
        Logger.warn(reason, details);
    }

    private void submit(RegionReader.Chunk chunk) {
        // Bound retained payloads independently of the number of large .mcc chunks.
        while (this.isRunning && (this.queuedBytes.get() + chunk.bytes().length > (64 << 20)
                || this.totalChunks.get() - this.chunksProcessed.get() >= 10_000)) {
            java.util.concurrent.locks.LockSupport.parkNanos(1_000_000);
        }
        if (!this.isRunning) return;
        this.totalChunks.incrementAndGet();
        this.queuedBytes.addAndGet(chunk.bytes().length);
        this.jobQueue.add(() -> {
            try {
                if (!this.isRunning) return;
                var version = RegionFileVersion.fromId(chunk.codec());
                if (version == null) throw new IOException("Unknown chunk codec " + chunk.codec());
                try (var stream = new DataInputStream(version.wrap(new ByteArrayInputStream(chunk.bytes())))) {
                    var nbt = NbtIo.read(stream, NbtAccounter.create(64L << 20));
                    if (this.importChunkNBT(nbt, chunk.x(), chunk.z())) this.importedChunks.incrementAndGet();
                }
            } catch (Exception e) {
                this.failed("Cannot import chunk " + chunk.x() + ", " + chunk.z(), e);
            } finally {
                this.queuedBytes.addAndGet(-chunk.bytes().length);
                this.updateCallback.onUpdate(this.chunksProcessed.incrementAndGet(), this.estimatedTotalChunks.get());
            }
        });
        this.service.execute();
    }

    public boolean isBusy() {
        return this.isRunning || (this.worker == null && this.source != null);
    }

    public boolean isRunning() {
        return this.isRunning;
    }

    private boolean importChunkNBT(CompoundTag chunk, int expectedX, int expectedZ) throws IOException {
        var ver = chunk.getInt("DataVersion");
        if (ver.isEmpty()) throw new IOException("Missing chunk data version");
        var curVer = SharedConstants.getCurrentVersion().dataVersion().version();
        if (ver.get() != curVer) {
            chunk = DataFixers.getDataFixer().update(References.CHUNK, new Dynamic<>(NbtOps.INSTANCE, chunk),
                    ver.get(), curVer).getValue().asCompound().orElseThrow(() -> new IOException("Chunk upgrade failed"));
        }
        var status = chunk.read(SerializableChunkData.STATUS_TAG, ChunkStatus.CODEC).orElse(null);
        if (status != ChunkStatus.FULL && status != ChunkStatus.EMPTY) return false;
        int x = chunk.getInt("xPos").orElseThrow();
        int z = chunk.getInt("zPos").orElseThrow();
        if (x != expectedX || z != expectedZ) throw new IOException("Chunk coordinates do not match region slot");
        for (var sectionE : chunk.getList("sections").orElseThrow()) {
            var section = (CompoundTag) sectionE;
            int y = section.getInt("Y").orElseThrow();
            if ((byte) y != y) throw new IOException("Invalid section height " + y);
            this.importSectionNBT(x, y, z, section);
        }
        return true;
    }

    private static final byte[] EMPTY = new byte[0];
    private static final ThreadLocal<VoxelizedSection> SECTION_CACHE = ThreadLocal.withInitial(VoxelizedSection::createEmpty);
    private void importSectionNBT(int x, int y, int z, CompoundTag section) {
        if (section.getCompound("block_states").isEmpty()) {
            return;
        }

        byte[] blockLightData = section.getByteArray("BlockLight").orElse(EMPTY);
        byte[] skyLightData = section.getByteArray("SkyLight").orElse(EMPTY);

        DataLayer blockLight;
        if (blockLightData.length != 0) {
            blockLight = new DataLayer(blockLightData);
        } else {
            blockLight = null;
        }

        DataLayer skyLight;
        if (skyLightData.length != 0) {
            skyLight = new DataLayer(skyLightData);
        } else {
            skyLight = null;
        }

        var blockStatesRes = blockStateCodec.parse(NbtOps.INSTANCE, section.getCompound("block_states").get());
        // A partial palette can silently replace already cached terrain with air.
        var blockStates = blockStatesRes.getOrThrow();
        var biomes = this.defaultBiomeProvider;
        var optBiomes = section.getCompound("biomes");
        if (optBiomes.isPresent()) {
            biomes = this.biomeCodec.parse(NbtOps.INSTANCE, optBiomes.get()).getOrThrow();
        }
        VoxelizedSection csec = WorldConversionFactory.convert(
                SECTION_CACHE.get().setPosition(x, y, z),
                this.world.getMapper(),
                blockStates,
                biomes,
                (bx, by, bz) -> {
                    int block = 0;
                    int sky = 0;
                    if (blockLight != null) {
                        block = blockLight.get(bx, by, bz);
                    }
                    if (skyLight != null) {
                        sky = skyLight.get(bx, by, bz);
                    }
                    return (byte) (sky|(block<<4));
                }
        );

        WorldVoxilizedSectionMipper.mipSection(csec, this.world.getMapper());
        WorldUpdater.insertUpdate(this.world, csec);
    }
}
