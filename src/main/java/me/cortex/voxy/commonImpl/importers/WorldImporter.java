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
import net.minecraft.world.level.levelgen.RetroGen;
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
    private final Codec<PalettedContainerRO<Holder<Biome>>> noiseBiomeCodec;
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
        this.noiseBiomeCodec = factory.noiseBiomeContainerCodec();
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
        if (ver.get() > curVer) throw new IOException("Newer chunk data version " + ver.get());
        if (ver.get() < curVer) {
            chunk = DataFixers.getDataFixer().update(References.CHUNK, new Dynamic<>(NbtOps.INSTANCE, chunk),
                    ver.get(), curVer).getValue().asCompound().orElseThrow(() -> new IOException("Chunk upgrade failed"));
        }
        var status = chunk.read(SerializableChunkData.STATUS_TAG, ChunkStatus.CODEC).orElse(null);
        // Upstream 26.4 accepts both native noise-biome chunks and upgraded chunks
        // waiting for Minecraft to regenerate their final biome colors.
        // The fixer also relabels unfinished 26.3 chunks. These must not overwrite a
        // finished cache when the target is below FULL.
        boolean noise = status == ChunkStatus.NOISE_BIOMES && (ver.get() == curVer ||
                chunk.read("retrogen", RetroGen.CODEC).map(RetroGen::targetStatus).orElse(null) == ChunkStatus.FULL);
        if (status != ChunkStatus.FULL && status != ChunkStatus.EMPTY && !noise) return false;
        int x = chunk.getInt("xPos").orElseThrow();
        int z = chunk.getInt("zPos").orElseThrow();
        if (x != expectedX || z != expectedZ) throw new IOException("Chunk coordinates do not match region slot");
        // Reject a bad section before replacing valid terrain from earlier sections in the same chunk.
        var decoded = new ArrayList<DecodedSection>();
        var heights = new java.util.BitSet();
        for (var tag : chunk.getList("sections").orElseThrow()) {
            if (!(tag instanceof CompoundTag section)) throw new IOException("Invalid chunk section");
            int y = section.getInt("Y").orElseThrow();
            // A level-zero storage section contains two 16-block Anvil sections.
            int index = (y << 1) ^ (y >> 31); // Keep the common heights in the first BitSet word.
            if (y < -4096 || y > 4095 || heights.get(index)) throw new IOException("Invalid or duplicate section height " + y);
            heights.set(index);
            if (!section.contains("block_states")) continue; // Light-only section.
            var states = this.blockStateCodec.parse(NbtOps.INSTANCE, section.getCompound("block_states").orElseThrow())
                    .getOrThrow();
            var biomes = this.defaultBiomeProvider;
            if (section.contains("biomes")) {
                biomes = this.biomeCodec.parse(NbtOps.INSTANCE, section.getCompound("biomes").orElseThrow()).getOrThrow();
            } else if (section.contains("noise_biomes")) {
                biomes = this.noiseBiomeCodec.parse(NbtOps.INSTANCE, section.getCompound("noise_biomes").orElseThrow()).getOrThrow();
            }
            decoded.add(new DecodedSection(y, states, biomes, light(section, "BlockLight"), light(section, "SkyLight")));
        }
        for (var part : decoded) {
            var data = WorldConversionFactory.convert(SECTION_CACHE.get().setPosition(x, part.y, z),
                    this.world.getMapper(), part.states, part.biomes, part::light);
            WorldVoxilizedSectionMipper.mipSection(data, this.world.getMapper());
            WorldUpdater.insertUpdate(this.world, data);
        }
        return true;
    }

    private static final ThreadLocal<VoxelizedSection> SECTION_CACHE = ThreadLocal.withInitial(VoxelizedSection::createEmpty);

    private static DataLayer light(CompoundTag section, String name) throws IOException {
        if (!section.contains(name)) return null;
        var bytes = section.getByteArray(name).orElseThrow();
        if (bytes.length == 0) return null;
        if (bytes.length != DataLayer.SIZE) throw new IOException("Invalid " + name + " length " + bytes.length);
        return new DataLayer(bytes);
    }

    private record DecodedSection(int y, PalettedContainer<BlockState> states, PalettedContainerRO<Holder<Biome>> biomes,
                                  DataLayer block, DataLayer sky) {
        private byte light(int x, int y, int z) {
            int blockLight = this.block == null ? 0 : this.block.get(x, y, z);
            int skyLight = this.sky == null ? 0 : this.sky.get(x, y, z);
            return (byte) ((blockLight << 4) | skyLight);
        }
    }
}
