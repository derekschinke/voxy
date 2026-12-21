package me.cortex.voxy.common.config.storage.rocksdb;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import me.cortex.voxy.common.config.ConfigBuildCtx;
import me.cortex.voxy.common.config.storage.StorageBackend;
import me.cortex.voxy.common.config.storage.StorageConfig;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.world.WorldEngine;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.rocksdb.*;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongConsumer;

public class RocksDBStorageBackend extends StorageBackend {
    private final RocksDB db;
    private final ColumnFamilyHandle worldSections;
    private final ColumnFamilyHandle idMappings;
    private final ReadOptions sectionReadOps;
    private final WriteOptions sectionWriteOps;

    private final List<AbstractImmutableNativeReference> closeList = new ArrayList<>();

    private <T extends AbstractImmutableNativeReference> T own(T resource) {
        this.closeList.add(resource);
        return resource;
    }

    public RocksDBStorageBackend(String path) {
        RocksDB.loadLibrary();
        var handles = new ArrayList<ColumnFamilyHandle>();
        RocksDB opened = null;
        try {
            var cache = own(new HyperClockCache(128 * 1024L * 1024L, 0, 4, false));
            var filter = own(new BloomFilter(10));
            var small = own(new ColumnFamilyOptions())
                    .setCompressionType(CompressionType.ZSTD_COMPRESSION)
                    .optimizeForSmallDb();
            var terrain = own(new ColumnFamilyOptions())
                    .setCompressionType(CompressionType.NO_COMPRESSION)
                    .setCompactionPriority(CompactionPriority.MinOverlappingRatio)
                    .setLevelCompactionDynamicLevelBytes(true)
                    .optimizeForPointLookup(128)
                    .setTableFormatConfig(new BlockBasedTableConfig()
                            .setCacheIndexAndFilterBlocksWithHighPriority(true)
                            .setBlockCache(cache)
                            .setDataBlockHashTableUtilRatio(0.75)
                            .setDataBlockIndexType(DataBlockIndexType.kDataBlockBinaryAndHash)
                            .setFilterPolicy(filter));
            var families = List.of(
                    new ColumnFamilyDescriptor(RocksDB.DEFAULT_COLUMN_FAMILY, small),
                    new ColumnFamilyDescriptor("world_sections".getBytes(), terrain),
                    new ColumnFamilyDescriptor("id_mappings".getBytes(), small));
            var options = own(new DBOptions())
                    .setAvoidUnnecessaryBlockingIO(true)
                    .setIncreaseParallelism(2)
                    .setCreateIfMissing(true)
                    .setCreateMissingColumnFamilies(true)
                    .setMaxTotalWalSize(128L * 1024 * 1024);
            try {
                opened = RocksDB.open(options, path, families, handles);
            } finally {
                this.closeList.addAll(handles);
            }
            this.db = opened;
            this.sectionReadOps = own(new ReadOptions());
            this.sectionWriteOps = own(new WriteOptions());
            this.worldSections = handles.get(1);
            this.idMappings = handles.get(2);
            this.db.flushWal(true);
        } catch (RocksDBException | RuntimeException | Error failure) {
            // A second process can be holding LOCK. Release all options even if open itself failed.
            this.closeList.reversed().forEach(AbstractImmutableNativeReference::close);
            if (opened != null) opened.close();
            if (failure instanceof Error error) throw error;
            if (failure instanceof RuntimeException runtime) throw runtime;
            throw new RuntimeException(failure);
        }
    }

    @Override
    public void iteratePositions(int level, LongConsumer consumer) {
        try (var stack = MemoryStack.stackPush()) {
            try (var iter = this.db.newIterator(this.worldSections, this.sectionReadOps)) {
                ByteBuffer keyBuff = stack.calloc(8);
                long keyBuffPtr = MemoryUtil.memAddress(keyBuff);
                //TODO: this can be optimized if needed by useing a prefix-seek https://github.com/facebook/rocksdb/wiki/Prefix-Seek

                if (level != -1) {//-1 means iterate all
                    var seekBuff = stack.calloc(8);
                    MemoryUtil.memPutLong(MemoryUtil.memAddress(seekBuff), Long.reverseBytes(Integer.toUnsignedLong(level) << 60));
                    iter.seek(seekBuff);//we seak to the first level
                } else {
                    iter.seekToFirst();
                }
                while (iter.isValid()) {
                    keyBuff.clear();
                    if (iter.key(keyBuff) != Long.BYTES) throw new IllegalStateException("Invalid RocksDB section key");
                    long key = Long.reverseBytes(MemoryUtil.memGetLong(keyBuffPtr));
                    if (level != -1 && WorldEngine.getLevel(key) != level) {
                        break;
                    }
                    consumer.accept(key);
                    iter.next();
                }
                iter.status();
            }
        } catch (RocksDBException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public MemoryBuffer getSectionData(long key, MemoryBuffer scratch) {
        try (var stack = MemoryStack.stackPush()){
            var buffer = stack.malloc(8);
            //HATE JAVA HATE JAVA HATE JAVA, Long.reverseBytes()
            //THIS WILL ONLY WORK ON LITTLE ENDIAN SYSTEM AAAAAAAAA ;-;

            MemoryUtil.memPutLong(MemoryUtil.memAddress(buffer), Long.reverseBytes(swizzlePos(key)));

            var result = this.db.get(this.worldSections,
                    this.sectionReadOps,
                    buffer,
                    MemoryUtil.memByteBuffer(scratch.address, (int) (scratch.size)));

            if (result == RocksDB.NOT_FOUND) {
                return null;
            }

            return scratch.subSize(result);
        } catch (RocksDBException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public void setSectionData(long key, MemoryBuffer data) {
        try (var stack = MemoryStack.stackPush()) {
            var keyBuff = stack.calloc(8);
            MemoryUtil.memPutLong(MemoryUtil.memAddress(keyBuff), Long.reverseBytes(swizzlePos(key)));
            this.db.put(this.worldSections, this.sectionWriteOps, keyBuff, data.asByteBuffer());
        } catch (RocksDBException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public void deleteSectionData(long key) {
        try {
            this.db.delete(this.worldSections, longToBytes(swizzlePos(key)));
        } catch (RocksDBException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public void putIdMapping(int id, ByteBuffer data) {
        try {
            var buffer = new byte[data.remaining()];
            data.duplicate().get(buffer);
            this.db.put(this.idMappings, intToBytes(id), buffer);
        } catch (
                RocksDBException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public Int2ObjectOpenHashMap<byte[]> getIdMappingsData() {
        var out = new Int2ObjectOpenHashMap<byte[]>();
        try (var iterator = this.db.newIterator(this.idMappings)) {
            for (iterator.seekToFirst(); iterator.isValid(); iterator.next()) {
                byte[] key = iterator.key();
                if (key.length != Integer.BYTES) throw new IllegalStateException("Invalid RocksDB mapping key");
                out.put(bytesToInt(key), iterator.value());
            }
            iterator.status();
        } catch (RocksDBException e) {
            throw new RuntimeException(e);
        }
        return out;
    }

    @Override
    public void flush() {
        try {
            this.db.flushWal(true);
        } catch (RocksDBException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public void close() {
        try {
            this.flush();
        } finally {
            this.closeList.reversed().forEach(AbstractImmutableNativeReference::close);
            try {
                this.db.closeE();
            } catch (RocksDBException e) {
                throw new RuntimeException(e);
            }
        }
    }

    private static byte[] intToBytes(int i) {
        return new byte[] {(byte)(i>>24), (byte)(i>>16), (byte)(i>>8), (byte) i};
    }
    private static int bytesToInt(byte[] i) {
        return (Byte.toUnsignedInt(i[0])<<24)|(Byte.toUnsignedInt(i[1])<<16)|(Byte.toUnsignedInt(i[2])<<8)|(Byte.toUnsignedInt(i[3]));
    }

    private static byte[] longToBytes(long l) {
        byte[] result = new byte[Long.BYTES];
        for (int i = Long.BYTES - 1; i >= 0; i--) {
            result[i] = (byte)(l & 0xFF);
            l >>= Byte.SIZE;
        }
        return result;
    }

    private static long bytesToLong(final byte[] b) {
        long result = 0;
        for (int i = 0; i < Long.BYTES; i++) {
            result <<= Byte.SIZE;
            result |= (b[i] & 0xFF);
        }
        return result;
    }

    public static class Config extends StorageConfig {
        @Override
        public StorageBackend build(ConfigBuildCtx ctx) {
            return new RocksDBStorageBackend(ctx.ensurePathExists(ctx.substituteString(ctx.resolvePath())));
        }

        public static String getConfigTypeName() {
            return "RocksDB";
        }
    }

    private static long swizzlePos(long key) {
        if (true) {
            return key;
        }
        if (WorldEngine.POS_FORMAT_VERSION != 1) throw new IllegalStateException("TODO: UPDATE THIS");
        return  (key&(0xFL<<60)) |
                Long.expand((key>>> 4)&((1L<<24)-1), 0b01010101010101010101010101010101_001001001001001001001001L) |
                Long.expand((key>>>52)&0xFF,         0b00000000000000000000000000000000_100100100100100100100100L) |
                Long.expand((key>>>28)&((1L<<24)-1), 0b10101010101010101010101010101010_010010010010010010010010L);
    }
}
