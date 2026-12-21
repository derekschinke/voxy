package me.cortex.voxy.common.config.compressors;

import me.cortex.voxy.common.config.ConfigBuildCtx;
import me.cortex.voxy.common.config.section.SectionSerializationStorage;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.util.ResizingThreadLocalMemoryBuffer;
import net.jpountz.lz4.LZ4Factory;
import org.lwjgl.system.MemoryUtil;

public class LZ4Compressor implements StorageCompressor {
    // A read-through cache may immediately compress another layer's decoded result.
    // Keep producer and consumer buffers disjoint, even when they share this codec.
    private final ResizingThreadLocalMemoryBuffer encoded = new ResizingThreadLocalMemoryBuffer(1024);
    private final ResizingThreadLocalMemoryBuffer decoded = new ResizingThreadLocalMemoryBuffer(
            SectionSerializationStorage.BIGGEST_SERIALIZED_SECTION_SIZE + 1024);

    private final net.jpountz.lz4.LZ4Compressor compressor;
    private final net.jpountz.lz4.LZ4SafeDecompressor decompressor;
    public LZ4Compressor() {
        this.decompressor = LZ4Factory.fastestInstance().safeDecompressor();
        this.compressor = LZ4Factory.fastestInstance().fastCompressor();
    }

    @Override
    public MemoryBuffer compress(MemoryBuffer saveData) {
        var res = this.encoded.get(this.compressor.maxCompressedLength((int) saveData.size)+4).createUntrackedUnfreeableReference();
        MemoryUtil.memPutInt(res.address, (int) saveData.size);
        int size = this.compressor.compress(saveData.asByteBuffer(), 0, (int) saveData.size, res.asByteBuffer(), 4, (int) res.size-4);
        return res.subSize(size+4);
    }

    @Override
    public MemoryBuffer decompress(MemoryBuffer saveData) {
        if (saveData.size <= 4) throw new IllegalArgumentException("Truncated LZ4 section header");
        int size = MemoryUtil.memGetInt(saveData.address);
        if (size <= 0 || size > SectionSerializationStorage.BIGGEST_SERIALIZED_SECTION_SIZE) {
            throw new IllegalArgumentException("Invalid decoded LZ4 section size " + size);
        }
        var res = this.decoded.get(size).createUntrackedUnfreeableReference();
        int decoded = this.decompressor.decompress(saveData.asByteBuffer(), 4, (int) saveData.size - 4,
                res.asByteBuffer(), 0, size);
        if (decoded != size) throw new IllegalArgumentException("Truncated LZ4 section");
        return res.subSize(decoded);
    }

    @Override
    public void close() {
    }

    public static class Config extends CompressorConfig {

        @Override
        public StorageCompressor build(ConfigBuildCtx ctx) {
            return new LZ4Compressor();
        }

        public static String getConfigTypeName() {
            return "LZ4";
        }
    }
}
