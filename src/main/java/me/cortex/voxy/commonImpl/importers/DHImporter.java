package me.cortex.voxy.commonImpl.importers;

import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.thread.Service;
import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.util.Pair;
import me.cortex.voxy.common.voxelization.VoxelizedSection;
import me.cortex.voxy.common.voxelization.WorldVoxilizedSectionMipper;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldUpdater;
import me.cortex.voxy.common.world.other.Mapper;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.zstd.ZSTDInBuffer;
import org.lwjgl.util.zstd.ZSTDOutBuffer;
import org.lwjgl.util.zstd.Zstd;
import org.tukaani.xz.XZInputStream;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

public class DHImporter implements IDataImporter {
    private final Connection db;
    private final WorldEngine engine;
    private final Service service;
    private final int bottomOfWorld;
    private final int worldHeightSections;
    private final Holder.Reference<Biome> defaultBiome;
    private final Registry<Biome> biomeRegistry;
    private final Registry<Block> blockRegistry;
    private volatile Thread runner;
    private volatile Outcome outcome = Outcome.COMPLETED;
    private volatile boolean isRunning = false;
    private final AtomicInteger processedChunks = new AtomicInteger();
    private int totalChunks;
    private IUpdateCallback updateCallback;

    private record Task(int x, int z, int fmt, int compression) {
        public long distanceFromZero() {
            return ((long)this.x)*this.x+((long)this.z)*this.z;
        }
    }
    private final ConcurrentLinkedDeque<Task> tasks = new ConcurrentLinkedDeque<>();
    private final AtomicInteger visitedChunks = new AtomicInteger();
    private final AtomicInteger failedSections = new AtomicInteger();
    private final AtomicInteger partialChunks = new AtomicInteger();

    private static final class WorkCTX {
        private final long[] storage;
        private final boolean[] present = new boolean[256];
        private final VoxelizedSection section = VoxelizedSection.createEmpty();

        WorkCTX(int worldHeight) {
            this.storage = new long[16 * 16 * worldHeight];
        }
    }

    public DHImporter(File file, WorldEngine worldEngine, Level mcWorld, ServiceManager servicePool, BooleanSupplier rateLimiter) {
        this(file, worldEngine, mcWorld.registryAccess().lookupOrThrow(Registries.BIOME),
                mcWorld.registryAccess().lookupOrThrow(Registries.BLOCK), mcWorld.getMinY(),
                mcWorld.getHeight(), servicePool, rateLimiter);
    }

    DHImporter(File file, WorldEngine worldEngine, Registry<Biome> biomes, Registry<Block> blocks,
               int minY, int height, ServiceManager servicePool, BooleanSupplier rateLimiter) {
        this.engine = worldEngine;
        this.biomeRegistry = biomes;
        this.defaultBiome = this.biomeRegistry.getOrThrow(Biomes.PLAINS);
        this.blockRegistry = blocks;
        this.bottomOfWorld = minY;
        this.worldHeightSections = (height + 15) / 16;

        try {
            this.db = DriverManager.getConnection("jdbc:sqlite:" + file.toPath().toUri().toASCIIString() + "?mode=ro");
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
        this.service = servicePool.createService(() -> {
            try {
                // Older format 1 databases have no adjacency columns.
                var stmt = this.db.prepareStatement("SELECT * FROM FullData WHERE DetailLevel = 0 AND PosX = ? AND PosZ = ?");
                var ctx = new WorkCTX(this.worldHeightSections * 16);
                return new Pair<>(() -> {
                    var task = this.tasks.remove();
                    try {
                        this.importSection(stmt, ctx, task);
                    } catch (RuntimeException e) {
                        this.failedSections.incrementAndGet();
                        Logger.error("Could not write DH section " + task.x + ", " + task.z, e);
                    }
                }, () -> {
                    try {
                        stmt.close();
                    } catch (SQLException e) {
                        Logger.warn("Could not close DH statement", e);
                    }
                });
            } catch (SQLException e) {
                // Account for failed statement creation so the producer can drain its queue.
                Logger.error("Could not prepare DH import", e);
                return new Pair<>(() -> {
                    this.tasks.remove();
                    this.failedSections.incrementAndGet();
                    this.updateCallback.onUpdate(this.visitedChunks.addAndGet(16), this.totalChunks);
                }, () -> {});
            }
        }, 10, "DH Importer", rateLimiter);
    }

    public synchronized void runImport(IUpdateCallback updateCallback, ICompletionCallback completionCallback) {
        if (this.runner != null) {
            throw new IllegalStateException();
        }
        this.engine.acquireRef();
        this.updateCallback = updateCallback;
        this.runner = new Thread(() -> {
            try {
                this.queueSections();
            } catch (SQLException | RuntimeException e) {
                this.outcome = Outcome.FAILED;
                Logger.error("Could not read DH sections", e);
            } catch (InterruptedException e) {
                this.isRunning = false;
                Thread.currentThread().interrupt();
            } finally {
                // The queue can empty while workers are still writing their last chunks.
                this.service.shutdown();
                try {
                    this.db.close();
                } catch (SQLException e) {
                    Logger.warn("Could not close DH database", e);
                }
                this.engine.releaseRef();
                this.tasks.clear();
                if (!this.isRunning) this.outcome = Outcome.CANCELLED;
                else if (this.outcome == Outcome.COMPLETED && this.failedSections.get() > 0) this.outcome = Outcome.PARTIAL;
                this.isRunning = false;
                Logger.info("DH import wrote " + this.processedChunks.get() + " chunks, " +
                        this.failedSections.get() + " sections failed, merged " +
                        this.partialChunks.get() + " incomplete chunks");
                completionCallback.onCompletion(this.processedChunks.get());
            }
        }, "DH Importer");
        this.isRunning = true;
        this.runner.setDaemon(true);
        this.runner.start();
    }

    private void queueSections() throws SQLException, InterruptedException {
        Queue<Task> queue = new PriorityQueue<>(Comparator.comparingLong(Task::distanceFromZero));
        try (var stmt = this.db.createStatement();
             var rows = stmt.executeQuery("SELECT PosX,PosZ,CompressionMode,DataFormatVersion FROM FullData WHERE DetailLevel = 0")) {
            while (this.isRunning && rows.next()) {
                int compression = rows.getInt(3);
                int format = rows.getInt(4);
                if (format < 1 || format > 3 || (compression != 3 && compression != 4)) {
                    Logger.warn("Unsupported DH format " + format + " or compression " + compression);
                    this.failedSections.incrementAndGet();
                    continue;
                }
                long x = rows.getLong(1), z = rows.getLong(2);
                if (x < -(1L << 22) || x >= (1L << 22) || z < -(1L << 22) || z >= (1L << 22)) {
                    this.failedSections.incrementAndGet();
                    Logger.warn("DH coordinates exceed Voxy storage range: " + x + ", " + z);
                    continue;
                }
                queue.add(new Task((int) x, (int) z, format, compression));
            }
        }

        this.totalChunks = queue.size() * 16;
        while (this.isRunning && !queue.isEmpty()) {
            this.tasks.add(queue.remove());
            this.service.execute();
            while (this.isRunning && this.tasks.size() > 100) {
                Thread.sleep(50);
            }
        }
        while (this.isRunning && !this.tasks.isEmpty()) {
            Thread.sleep(10);
        }
    }

    private static String getSerialBlockState(BlockState state) {
        var props = new ArrayList<>(state.getProperties());
        props.sort((a, b) -> a.getName().compareTo(b.getName()));
        StringBuilder b = new StringBuilder();
        for (var prop : props) {
            String val = "NULL";
            if (state.hasProperty(prop)) {
                val = state.getValue(prop).toString();
            }
            b.append("{").append(prop.getName()).append(":").append(val).append("}");
        }
        return b.toString();
    }

    //TODO: add global mapping cache (with thread local secondary cache)
    private long[] readMappings(InputStream in) throws IOException {
        final String BLOCK_STATE_SEPARATOR_STRING = "_DH-BSW_";
        final String STATE_STRING_SEPARATOR = "_STATE_";
        var stream = new DataInputStream(in);
        int entries = stream.readInt();
        if (entries < 0 || entries > 1 << 22) {
            throw new IOException("Invalid DH mapping count: " + entries);
        }
        long[] out = new long[entries];
        for (int i = 0; i < entries; i++) {
            int biomeId;
            int blockId;
            String encEntry = stream.readUTF();
            int idx = encEntry.indexOf(BLOCK_STATE_SEPARATOR_STRING);
            if (idx == -1) {
                throw new IOException("Invalid DH mapping at index " + i);
            }
            {
                var biomeRes = Identifier.tryParse(encEntry.substring(0, idx));
                if (biomeRes == null) {
                    throw new IOException("Invalid biome identifier at DH mapping " + i);
                }
                var biome = this.biomeRegistry.get(biomeRes).orElse(this.defaultBiome);
                biomeId = this.engine.getMapper().getIdForBiome(biome);
            }
            {
                int b = idx + BLOCK_STATE_SEPARATOR_STRING.length();
                if (encEntry.substring(b).equals("AIR")) {
                    blockId = 0;
                } else {
                    var sIdx = encEntry.indexOf(STATE_STRING_SEPARATOR, b);
                    String bStateStr = null;
                    if (sIdx != -1) {
                        bStateStr = encEntry.substring(sIdx + STATE_STRING_SEPARATOR.length());
                    }
                    var bId = Identifier.tryParse(encEntry.substring(b, sIdx != -1 ? sIdx : encEntry.length()));
                    if (bId == null) {
                        throw new IOException("Invalid block identifier at DH mapping " + i);
                    }
                    var maybeBlock = this.blockRegistry.get(bId);
                    Block block = Blocks.AIR;
                    if (maybeBlock.isPresent()) {
                        block = maybeBlock.get().value();
                    }
                    var state = block.defaultBlockState();
                    if (bStateStr != null && block != Blocks.AIR) {
                        boolean found = false;
                        for (BlockState bState : block.getStateDefinition().getPossibleStates()) {
                            if (getSerialBlockState(bState).equals(bStateStr)) {
                                state = bState;
                                found = true;
                                break;
                            }
                        }
                        if (!found) {
                            Logger.warn("Could not find block state with data", encEntry.substring(b));
                        }
                    }
                    if (block  == Blocks.AIR) {
                        Logger.warn("Could not find block entry with id:", bId);
                    }
                    blockId = this.engine.getMapper().getIdForBlockState(state);
                }
            }
            out[i] = Mapper.composeMappingId((byte) 0, blockId, biomeId);
        }
        if (stream.read() != -1) {
            throw new IOException("Trailing DH mapping data");
        }
        return out;
    }

    private static int getId(long dp) {
        return (int)(dp&Integer.MAX_VALUE);
    }

    private static int getHeight(long dp) {
        return (int)((dp>>>32)&((1<<12)-1));
    }

    private static int getMinHeight(long dp) {
        return (int)((dp>>>(32+12))&((1<<12)-1));
    }

    private static int getSkyLight(long dp) {
        return (int)((dp>>>(32+12+12))&0xF);
    }

    private static int getBlockLight(long dp) {
        return (int)((dp>>>(32+12+12+4))&0xF);
    }

    private static InputStream decompress(ResultSet row, String column, int compression) throws SQLException, IOException {
        byte[] bytes = row.getBytes(column);
        if (bytes == null || bytes.length == 0) {
            throw new IOException("Missing DH stream " + column);
        }
        return decompress(bytes, column, compression);
    }

    static InputStream decompress(byte[] bytes, String column, int compression) throws IOException {
        if (compression == 3) {
            return new XZInputStream(new ByteArrayInputStream(bytes), 64 * 1024);
        }

        // Each of the five column streams must stay valid while the others are decoded.
        ByteBuffer source = MemoryUtil.memAlloc(bytes.length);
        try {
            source.put(bytes).flip();
            long size = Zstd.ZSTD_getFrameContentSize(source);
            if (size == Zstd.ZSTD_CONTENTSIZE_UNKNOWN) return decodeStreaming(source, column);
            if (size < 0 || size > 64 * 1024 * 1024) {
                throw new IOException("Invalid DH Zstandard frame size for " + column + ": " + size);
            }
            ByteBuffer destination = MemoryUtil.memAlloc((int) size);
            try {
                long written = Zstd.ZSTD_decompress(destination, source);
                if (Zstd.ZSTD_isError(written)) {
                    throw new IOException("Could not decode " + column + ": " + Zstd.ZSTD_getErrorName(written));
                }
                byte[] decoded = new byte[(int) written];
                destination.get(decoded);
                return new ByteArrayInputStream(decoded);
            } finally {
                MemoryUtil.memFree(destination);
            }
        } finally {
            MemoryUtil.memFree(source);
        }
    }

    // Writers that stream directly into SQLite can omit the frame content size.
    // Apply the same 64 MiB limit to both decoded output and the decoder window.
    private static InputStream decodeStreaming(ByteBuffer source, String column) throws IOException {
        long context = Zstd.ZSTD_createDStream();
        if (context == 0) throw new IOException("Cannot create DH Zstandard decoder");
        try (var stack = MemoryStack.stackPush()) {
            long configured = Zstd.ZSTD_DCtx_setParameter(context, Zstd.ZSTD_d_windowLogMax, 26);
            if (Zstd.ZSTD_isError(configured)) throw new IOException(Zstd.ZSTD_getErrorName(configured));
            var input = ZSTDInBuffer.malloc(stack).set(source, 0);
            var buffer = MemoryUtil.memAlloc(64 * 1024);
            try {
                var output = ZSTDOutBuffer.malloc(stack).set(buffer, 0);
                var decoded = new ByteArrayOutputStream();
                byte[] chunk = new byte[buffer.capacity()];
                while (true) {
                    long before = input.pos();
                    long remaining = Zstd.ZSTD_decompressStream(context, output.pos(0), input);
                    if (Zstd.ZSTD_isError(remaining)) throw new IOException(Zstd.ZSTD_getErrorName(remaining));
                    int written = (int) output.pos();
                    if (decoded.size() + written > (64 << 20)) throw new IOException("Oversized DH stream " + column);
                    buffer.get(0, chunk, 0, written);
                    decoded.write(chunk, 0, written);
                    if (remaining == 0 && input.pos() == input.size()) break;
                    if (written == 0 && input.pos() == before) throw new IOException("Truncated DH stream " + column);
                }
                return new ByteArrayInputStream(decoded.toByteArray());
            } finally {
                MemoryUtil.memFree(buffer);
            }
        } finally {
            Zstd.ZSTD_freeDStream(context);
        }
    }

    private long[][] readColumns(ResultSet row, Task task, int mappingSize) throws SQLException, IOException {
        int worldHeight = this.worldHeightSections * 16;
        try (var data = decompress(row, "Data", task.compression)) {
            if (task.fmt == 1) {
                return DHColumnReader.readLegacy(data, mappingSize, worldHeight);
            }
            try (var north = decompress(row, "NorthAdjData", task.compression);
                 var south = decompress(row, "SouthAdjData", task.compression);
                 var east = decompress(row, "EastAdjData", task.compression);
                 var west = decompress(row, "WestAdjData", task.compression)) {
                return DHColumnReader.read(data, north, south, east, west, mappingSize, worldHeight);
            }
        }
    }

    private void importSection(PreparedStatement stmt, WorkCTX ctx, Task task) {
        if (!this.isRunning || task == null) {
            return;
        }
        long[] mapping;
        long[][] columns;
        try {
            stmt.setInt(1, task.x);
            stmt.setInt(2, task.z);
            try (var row = stmt.executeQuery()) {
                if (!row.next()) {
                    throw new IOException("Missing DH section");
                }
                try (var stream = decompress(row, "Mapping", task.compression)) {
                    mapping = this.readMappings(stream);
                }
                columns = this.readColumns(row, task, mapping.length);
            }
        } catch (SQLException | IOException | IllegalArgumentException e) {
            this.failedSections.incrementAndGet();
            Logger.warn("Skipping DH section " + task.x + ", " + task.z + " in format " + task.fmt, e);
            this.updateCallback.onUpdate(this.visitedChunks.addAndGet(16), this.totalChunks);
            return;
        }

        for (int cx = 0; cx < 4; cx++) {
            for (int cz = 0; cz < 4; cz++) {
                if (!this.isRunning) {
                    return;
                }
                int populated = DHColumnReader.countColumns(columns, cx, cz);
                if (populated != 0) {
                    this.fillChunk(ctx.storage, ctx.present, columns, mapping, cx, cz);
                    this.insertChunk(ctx, task.x * 4 + cx, task.z * 4 + cz, populated != 256);
                    this.processedChunks.incrementAndGet();
                    if (populated != 256) this.partialChunks.incrementAndGet();
                }
                this.updateCallback.onUpdate(this.visitedChunks.incrementAndGet(), this.totalChunks);
            }
        }
    }

    private void fillChunk(long[] storage, boolean[] present, long[][] columns, long[] mapping, int cx, int cz) {
        Arrays.fill(storage, 0);
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                long[] column = columns[(cx * 16 + x) * 64 + cz * 16 + z];
                present[z * 16 + x] = column.length != 0;
                for (long point : column) {
                    long block = Mapper.withLight(mapping[getId(point)], (getBlockLight(point) << 4) | getSkyLight(point));
                    int start = getMinHeight(point);
                    int end = Math.min(start + getHeight(point), this.worldHeightSections * 16);
                    for (int y = start; y < end; y++) {
                        storage[(y << 8) | (z << 4) | x] = block;
                    }
                }
            }
        }
    }

    private void insertChunk(WorkCTX ctx, int chunkX, int chunkZ, boolean partial) {
        VoxelizedSection section = ctx.section;
        for (int sy = 0; sy < this.worldHeightSections; sy++) {
            int nonAirCount = 0;
            for (int i = 0; i < 4096; i++) {
                long block = ctx.storage[sy * 4096 + i];
                section.section[i] = block;
                if (!Mapper.isAir(block)) {
                    nonAirCount++;
                }
            }
            section.lvl0NonAirCount = nonAirCount;
            if (!partial) WorldVoxilizedSectionMipper.mipSection(section, this.engine.getMapper());
            section.setPosition(chunkX, sy + (this.bottomOfWorld >> 4), chunkZ);
            WorldUpdater.insertUpdate(this.engine, section, partial ? ctx.present : null);
        }
    }

    public void shutdown() {
        this.isRunning = false;
        WorldImporter.awaitWorker(this.runner);
    }

    @Override
    public Outcome outcome() {
        return this.outcome;
    }

    @Override
    public boolean isRunning() {
        return this.isRunning;
    }

    @Override
    public WorldEngine getEngine() {
        return this.engine;
    }

    public static final boolean HasRequiredLibraries;

    static {
        boolean hasJDBC = false;
        try {
            Class.forName("org.sqlite.JDBC");
            Class.forName("org.tukaani.xz.XZInputStream");
            hasJDBC = true;
        } catch (ClassNotFoundException | NoClassDefFoundError e) {
            //throw new RuntimeException(e);
            Logger.warn("Unable to load sqlite JDBC or lzma decompressor, DHImporting wont be available");
        }
        HasRequiredLibraries = hasJDBC;
    }

}
